//! Explicit, pinned, hash-verified standalone Python recognizer installations.
use super::*;
use std::sync::atomic::AtomicBool;
#[derive(Clone, Deserialize)]
struct Asset {
    name: String,
    url: String,
    size: u64,
    sha256: String,
}
#[derive(Deserialize)]
struct Manifest {
    runtime: Vec<Asset>,
    models: std::collections::BTreeMap<String, Vec<Asset>>,
}
fn manifest_json(engine: &str) -> &'static str {
    match engine {
        "haas_ja" => include_str!("../../native/haas/assets.json"),
        _ => include_str!("../../native/faster-whisper/assets.json"),
    }
}
fn manifest(engine: &str) -> Manifest {
    serde_json::from_str(manifest_json(engine)).expect("pinned ASR manifest")
}
fn assets(engine: &str) -> AppResult<Vec<Asset>> {
    let mut manifest = manifest(engine);
    let model = manifest
        .models
        .remove(engine)
        .ok_or_else(|| invalid("未知识别模型"))?;
    manifest.runtime.extend(model);
    Ok(manifest.runtime)
}
const INSTALLER: &str = r#"import pathlib,sys,zipfile
root=pathlib.Path(sys.argv[1]); target=root/'Lib'/'site-packages'; target.mkdir(parents=True,exist_ok=True)
for name in sys.argv[2:]:
    wheel = root / name
    with zipfile.ZipFile(wheel) as archive:
        archive.extractall(target)
    wheel.unlink()
"#;
impl RecognitionService {
    pub fn python_model_directory(&self, engine: &str) -> AppResult<PathBuf> {
        let name = match engine {
            "kotoba_whisper" => "kotoba-whisper-v2-1.2.1",
            "haas_ja" => "haas-ja-v1.5-int8",
            _ => return Err(invalid("未知识别模型")),
        };
        Ok(self.models_dir.join(name))
    }
    pub fn python_model_bytes(&self, engine: &str) -> u64 {
        assets(engine)
            .map(|files| files.iter().map(|a| a.size).sum())
            .unwrap_or(0)
    }
    pub fn python_model_installed(&self, engine: &str) -> bool {
        let Ok(dir) = self.python_model_directory(engine) else {
            return false;
        };
        if ![
            "python.exe",
            "python312.dll",
            "python312.zip",
            "worker.py",
            "installed.json",
            "Lib/site-packages/numpy/__init__.py",
            if engine == "haas_ja" {
                "Lib/site-packages/onnxruntime/__init__.py"
            } else {
                "Lib/site-packages/faster_whisper/__init__.py"
            },
        ]
        .iter()
        .all(|p| dir.join(p).is_file())
        {
            return false;
        }
        manifest(engine).models.get(engine).is_some_and(|files| {
            files.iter().all(|a| {
                dir.join(&a.name)
                    .metadata()
                    .is_ok_and(|m| m.len() == a.size)
            })
        })
    }
    pub fn start_python_model(&self, engine: String) -> AppResult<()> {
        let target = self.python_model_directory(&engine)?;
        let label = super::super::subtitle_preferences::engine_name(&engine)?;
        let mut cancel = Self::begin(&self.recognition, format!("下载 {label} 模型与运行库…"))?;
        let service = self.clone();
        tauri::async_runtime::spawn(async move {
            let staging = if engine == "haas_ja" {
                target.with_file_name("haas-ja-v1.5-int8.part")
            } else {
                target.with_extension("part")
            };
            let result = tokio::select! {
                biased;
                result=service.install_python_model(&engine,&target,&staging)=>Some(result),
                _=cancel.changed()=>None,
            };
            // Preserve verified downloads and partial files after failure or cancellation.
            Self::finish(&service.recognition, result);
        });
        Ok(())
    }
    async fn install_python_model(
        &self,
        engine: &str,
        target: &Path,
        staging: &Path,
    ) -> AppResult<()> {
        if target.exists() {
            return Err(invalid("模型目录已存在，请先在设置中删除该模型再重装"));
        }
        let files = assets(engine)?;
        tokio::fs::create_dir_all(staging.join("model"))
            .await
            .map_err(io_error)?;
        self.recognition.lock().job.total = Some(files.iter().map(|a| a.size).sum());
        let downloads = staging.join("downloads");
        tokio::fs::create_dir_all(downloads.join("model"))
            .await
            .map_err(io_error)?;
        for asset in &files {
            self.recognition.lock().job.label = format!("下载 {}", asset.name);
            self.download_model_asset(
                &downloads.join(&asset.name),
                &asset.url,
                asset.size,
                &asset.sha256,
            )
            .await?;
        }
        // Extract from verified cached inputs; installation may consume its copies.
        self.recognition.lock().job.label = "校验完成，准备安装文件…".into();
        for asset in &files {
            tokio::fs::copy(downloads.join(&asset.name), staging.join(&asset.name))
                .await
                .map_err(io_error)?;
        }
        self.recognition.lock().job.label = "准备独立识别运行库…".into();
        let tar =
            PathBuf::from(std::env::var_os("SystemRoot").unwrap_or_else(|| "C:\\Windows".into()))
                .join("System32/tar.exe");
        let mut command = tokio::process::Command::new(tar);
        command
            .arg("-xf")
            .arg(staging.join("python.zip"))
            .arg("-C")
            .arg(staging)
            .kill_on_drop(true);
        #[cfg(windows)]
        command.creation_flags(0x08000000);
        if !command.output().await.map_err(io_error)?.status.success() {
            return Err(invalid("无法解压独立 Python 运行库"));
        }
        tokio::fs::write(
            staging.join("python312._pth"),
            "python312.zip\n.\nLib/site-packages\n",
        )
        .await
        .map_err(io_error)?;
        tokio::fs::write(staging.join("install.py"), INSTALLER)
            .await
            .map_err(io_error)?;
        let mut command = tokio::process::Command::new(staging.join("python.exe"));
        command
            .arg("-I")
            .arg(staging.join("install.py"))
            .arg(staging)
            .args(
                files
                    .iter()
                    .filter(|a| a.name.ends_with(".whl"))
                    .map(|a| &a.name),
            )
            .kill_on_drop(true);
        #[cfg(windows)]
        command.creation_flags(0x08000000);
        if !command.output().await.map_err(io_error)?.status.success() {
            return Err(invalid("无法安装独立识别依赖"));
        }
        let (check, script) = if engine == "haas_ja" {
            (
                "import numpy, onnxruntime, runtime, decoder",
                include_str!("../../native/haas/worker.py"),
            )
        } else {
            (
                "import faster_whisper, ctranslate2, numpy",
                include_str!("../../native/faster-whisper/worker.py"),
            )
        };
        let mut command = tokio::process::Command::new(staging.join("python.exe"));
        command.args(["-I", "-B", "-c", check]).kill_on_drop(true);
        #[cfg(windows)]
        command.creation_flags(0x08000000);
        if !command.output().await.map_err(io_error)?.status.success() {
            return Err(invalid("识别运行库加载失败，请检查 Visual C++ 运行库"));
        }
        tokio::fs::write(staging.join("worker.py"), script)
            .await
            .map_err(io_error)?;
        tokio::fs::write(staging.join("installed.json"), manifest_json(engine))
            .await
            .map_err(io_error)?;
        for name in ["python.zip", "install.py"] {
            tokio::fs::remove_file(staging.join(name))
                .await
                .map_err(io_error)?;
        }
        tokio::fs::rename(staging, target).await.map_err(io_error)?;
        let _ = tokio::fs::remove_dir_all(target.join("downloads")).await;
        Ok(())
    }
    pub fn check_python_model(&self, engine: &str) -> AppResult<String> {
        let _lease = self
            .model_access
            .try_read()
            .map_err(|_| invalid("模型正在删除"))?;
        self.require_engine_for(engine)?;
        let cancel = AtomicBool::new(false);
        let mut worker = super::super::python_asr::PythonRecognizer::new(
            engine,
            &self.python_model_directory(engine)?,
            "ja",
            "",
            &cancel,
        )?;
        let probe: Vec<f32> = (0..16000).map(|i| (i as f32 * 0.1).sin() * 0.002).collect();
        worker.transcribe_phrases(&probe, 0, &cancel)?;
        Ok(format!("模型可用 · {}", worker.device))
    }
}
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn haas_is_japanese_only_and_its_files_are_independent() {
        let root = tempfile::tempdir().unwrap();
        let db = Database::open_and_migrate(&root.path().join("data"), &root.path().join("cache"))
            .unwrap();
        let service = RecognitionService::new(db.clone(), db.data_dir.clone(), "haas-test");
        let mut settings = service.settings().unwrap();
        assert_eq!(settings.preferences.recognition_engine, "haas_ja");
        settings.preferences.recognition_engine = "haas_ja".into();
        for language in ["zh", "auto", "ko", "yue", "en"] {
            settings.preferences.language = language.into();
            assert!(service.save_settings(settings.clone()).is_err());
        }
        settings.preferences.language = "ja".into();
        service.save_settings(settings.clone()).unwrap();
        assert_eq!(service.settings().unwrap(), settings);
        assert!(settings.preferences.recognition_prompt().is_empty());
        assert!(service
            .require_engine_for("haas_ja")
            .unwrap_err()
            .message
            .contains("Haas"));
        let dir = service.python_model_directory("haas_ja").unwrap();
        assert!(!dir.exists());
        let files = assets("haas_ja").unwrap();
        assert_eq!(service.python_model_bytes("haas_ja"), 720_965_170);
        for asset in &files {
            assert!(asset.url.starts_with("https://") && !asset.url.contains("/main/"));
            assert!(asset.size > 0 && hex::decode(&asset.sha256).unwrap().len() == 32);
            assert!(!asset.name.contains("..") && !Path::new(&asset.name).is_absolute());
        }
        let other = service.python_model_directory("kotoba_whisper").unwrap();
        std::fs::create_dir_all(&other).unwrap();
        std::fs::write(other.join("installed.json"), b"existing").unwrap();
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("installed.json"), b"incomplete").unwrap();
        assert!(!service.python_model_installed("haas_ja"));
        let lease = service.model_access.try_read().unwrap();
        assert!(service.delete_recognition_model("haas_ja").is_err());
        drop(lease);
        service.delete_recognition_model("haas_ja").unwrap();
        assert!(!dir.exists());
        assert_eq!(
            std::fs::read(other.join("installed.json")).unwrap(),
            b"existing"
        );
    }

    #[tokio::test]
    #[ignore = "requires the pinned Haas downloads under ASMR_HAAS_TEST_ASSETS"]
    async fn haas_install_and_recognize_synthetic_pcm() {
        use super::super::super::python_asr::PythonRecognizer;
        let seed =
            PathBuf::from(std::env::var_os("ASMR_HAAS_TEST_ASSETS").expect("isolated downloads"));
        let root = tempfile::tempdir().unwrap();
        let db = Database::open_and_migrate(&root.path().join("data"), &root.path().join("cache"))
            .unwrap();
        let service = RecognitionService::new(db.clone(), db.data_dir.clone(), "haas-test");
        let dir = service.python_model_directory("haas_ja").unwrap();
        let staging = dir.with_file_name("識別 test.part");
        let downloads = staging.join("downloads");
        std::fs::create_dir_all(downloads.join("model")).unwrap();
        for file in assets("haas_ja").unwrap() {
            std::fs::copy(seed.join(&file.name), downloads.join(&file.name)).unwrap();
        }
        service
            .install_python_model("haas_ja", &dir, &staging)
            .await
            .unwrap();
        assert!(service.python_model_installed("haas_ja"));
        assert!(!dir.join("downloads").exists());
        assert!(service
            .check_python_model("haas_ja")
            .unwrap()
            .contains("Haas-ja-v1.5"));
        let cancel = AtomicBool::new(false);
        let mut worker =
            PythonRecognizer::new("haas_ja", &dir, "ja", "", &cancel)
                .unwrap();
        assert!(worker
            .transcribe(&vec![0.; 320000], &cancel)
            .unwrap()
            .text
            .is_empty());
        let tone: Vec<f32> = (0..32000)
            .map(|i| (i as f32 * 0.08).sin() * 0.002)
            .collect();
        let result = worker.transcribe_comparison(&tone, &cancel, true).unwrap();
        assert_eq!(result.config["backend"], "haas_ja");
        assert_eq!(result.detected_language.as_deref(), Some("ja"));
        assert!(result
            .segments
            .iter()
            .all(|s| s.start >= 0. && s.start < s.end && s.end <= 2.));
        assert!(worker
            .transcribe(&[0.0; 160], &cancel)
            .unwrap()
            .text
            .is_empty());
        cancel.store(true, std::sync::atomic::Ordering::SeqCst);
        assert!(worker
            .transcribe(&tone, &cancel)
            .unwrap_err()
            .message
            .contains("取消"));
        drop(worker);
        service.delete_recognition_model("haas_ja").unwrap();
        assert!(!dir.exists());
    }
    #[test]
    fn t1513_ct2_manifest_and_model_selection_are_pinned_and_offline() {
        let root = tempfile::tempdir().unwrap();
        let db = Database::open_and_migrate(&root.path().join("data"), &root.path().join("cache"))
            .unwrap();
        let service = RecognitionService::new(db.clone(), db.data_dir.clone(), "ct2-test");
        for engine in super::super::super::subtitle_preferences::RECOGNITION_ENGINES {
            let mut settings = service.settings().unwrap();
            settings.preferences.recognition_engine = engine.into();
            service.save_settings(settings).unwrap();
            assert!(!service.python_model_installed(engine));
            assert!(service.require_engine_for(engine).is_err());
            assert!(!service.python_model_directory(engine).unwrap().exists());
            for asset in assets(engine).unwrap() {
                assert!(asset.url.starts_with("https://"));
                assert_eq!(asset.sha256.len(), 64);
                assert!(asset.size > 0);
                assert!(!asset.name.contains(".."));
            }
        }
        assert!(service.python_model_directory("../other").is_err());
    }
}
