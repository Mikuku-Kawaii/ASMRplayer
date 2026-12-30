use super::{fail, payload, read, save, AppResult, Client, Document, OAuth, SyncProvider, Value};
use parking_lot::Mutex;
use serde_json::json;
use std::{
    collections::{BTreeMap, HashMap},
    sync::{mpsc, LazyLock, OnceLock},
    time::Duration,
};
use tauri::Emitter;

pub struct SupabaseProvider;
pub(crate) static APP: OnceLock<tauri::AppHandle> = OnceLock::new();
static PENDING: LazyLock<Mutex<HashMap<String, mpsc::Sender<Value>>>> =
    LazyLock::new(Default::default);

// Only the main window hosts the official JS SDK. The caller keeps the sync
// service's operation lock throughout the exchange, including background runs.
fn request(request: Value) -> AppResult<Value> {
    let app = APP.get().ok_or_else(|| fail("播放器尚未就绪"))?;
    let id = uuid::Uuid::new_v4().to_string();
    let (tx, rx) = mpsc::channel();
    PENDING.lock().insert(id.clone(), tx);
    let result = app
        .emit_to("main", "sync:supabase", json!({"id":id,"request":request}))
        .map_err(|_| fail("无法启动 Supabase SDK"))
        .and_then(|_| {
            rx.recv_timeout(Duration::from_secs(60))
                .map_err(|_| fail("Supabase 请求超时"))
        });
    PENDING.lock().remove(&id);
    let result = result?;
    if let Some(error) = result["error"].as_str() {
        return Err(fail(error));
    }
    result
        .get("data")
        .cloned()
        .ok_or_else(|| fail("Supabase 响应无效"))
}
pub(crate) fn reply(id: &str, result: Value) {
    if let Some(tx) = PENDING.lock().remove(id) {
        let _ = tx.send(result);
    }
}
fn store_session(entry: &keyring::Entry, session: &Value) -> AppResult<()> {
    save(
        entry,
        session["refreshToken"]
            .as_str()
            .filter(|s| !s.is_empty())
            .ok_or_else(|| fail("登录凭据无效"))?,
    )
}
impl SyncProvider for SupabaseProvider {
    fn oauth(&self) -> Option<&OAuth> {
        None
    }
    fn login(&self, entry: &keyring::Entry, input: &Value) -> AppResult<()> {
        let action = if input["signup"] == true {
            "signup"
        } else {
            "login"
        };
        let session =
            request(json!({"action":action,"email":input["email"],"password":input["password"]}))?;
        store_session(entry, &session)
    }
    fn access_token(&self, _: &Client, entry: &keyring::Entry) -> AppResult<String> {
        let token = read(entry)?.ok_or_else(|| fail("请先登录 Supabase"))?;
        let data = request(json!({"action":"refresh","refreshToken":token}))?;
        store_session(entry, &data)?;
        Ok(json!({"userId":data["userId"],"accessToken":data["accessToken"],"expiresAt":data["expiresAt"]}).to_string())
    }
    fn download_sync_data(
        &self,
        _: &Client,
        token: &str,
        device: &str,
        doc: &mut Document,
    ) -> AppResult<Option<String>> {
        Watch::download(token, device, doc)?;
        Ok(None)
    }
    fn upload_sync_data(
        &self,
        _: &Client,
        token: &str,
        device: &str,
        doc: &Document,
        _: Option<&str>,
    ) -> AppResult<()> {
        let session: Value = super::super::codec::from_str(token)?;
        let _ = payload(doc)?;
        request(json!({"action":"upsert","session":session,"device":device,"document":doc}))?;
        Ok(())
    }
}

// Only kept in memory, and replaced on every successful full exchange.
// A timestamp is acknowledged only after the corresponding snapshot commits.
#[derive(Clone)]
pub(crate) struct Watch {
    session: Value,
    device: String,
    versions: BTreeMap<String, String>,
}

impl Watch {
    pub(crate) fn download(token: &str, device: &str, doc: &mut Document) -> AppResult<Self> {
        let mut watch = Self {
            session: super::super::codec::from_str(token)?,
            device: device.to_owned(),
            versions: BTreeMap::new(),
        };
        let mut cursor = String::new();
        loop {
            let row = request(json!({"action":"select","session":watch.session,"after":cursor}))?;
            if row == json!({}) { break; }
            let next = watch.read_row(&row, doc)?;
            if next <= cursor { return Err(fail("云端设备分页无效")); }
            cursor = next;
        }
        Ok(watch)
    }

    fn read_row(&mut self, row: &Value, doc: &mut Document) -> AppResult<String> {
        let device = row["device_id"].as_str().ok_or_else(|| fail("云端设备 ID 无效"))?;
        let time = row["updated_at"].as_str().ok_or_else(|| fail("云端设备版本无效"))?;
        let data = serde_json::to_vec(&row["sync_data"]).map_err(|_| fail("同步快照无效"))?;
        super::merge(doc, &data)?;
        if device != self.device {
            self.versions.insert(device.to_owned(), time.to_owned());
        }
        Ok(device.to_owned())
    }

    pub(crate) fn expired(&self, now: i64) -> bool {
        self.session["expiresAt"].as_i64().is_none_or(|end| now + 60 >= end)
    }

    pub(crate) fn token(&self) -> String {
        self.session.to_string()
    }

    pub(crate) fn matches_device(&self, device: &str) -> bool {
        self.device == device
    }

    pub(crate) fn changes(&self) -> AppResult<Option<(Self, Document)>> {
        self.fetch_changes(request)
    }

    fn fetch_changes(&self, mut call: impl FnMut(Value) -> AppResult<Value>) -> AppResult<Option<(Self, Document)>> {
        let result = call(json!({"action":"changes","session":self.session,
            "device":self.device,"versions":self.versions}))?;
        let devices = result["devices"].as_array().ok_or_else(|| fail("云端设备列表无效"))?;
        if devices.is_empty() { return Ok(None); }
        let mut next = self.clone();
        let mut incoming = Document::default();
        for device in devices {
            let id = device.as_str().filter(|s| !s.is_empty() && *s != self.device)
                .ok_or_else(|| fail("云端设备 ID 无效"))?;
            let row = call(json!({"action":"select","session":self.session,"device":id}))?;
            if row["device_id"] != id { return Err(fail("云端设备已变化，请重试")); }
            next.read_row(&row, &mut incoming)?;
        }
        Ok(Some((next, incoming)))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::device_sync::{catalog, tests::fixture};

    fn initial() -> Watch {
        Watch {
            session: json!({"userId":"fixture","expiresAt": 10_000}),
            device: "desktop".into(),
            versions: BTreeMap::from([("phone".to_owned(), "v1".to_owned())]),
        }
    }

    #[test]
    fn unchanged_or_failed_checks_never_acknowledge_a_new_version() {
        let watch = initial();
        assert!(!watch.expired(9000));
        assert!(watch.expired(9940));
        assert!(watch.fetch_changes(|req| {
            assert_eq!(req["action"], "changes");
            assert_eq!(req["device"], "desktop");
            assert_eq!(req["versions"], json!({"phone":"v1"}));
            Ok(json!({"devices":[]}))
        }).unwrap().is_none());
        assert!(watch.fetch_changes(|req| {
            if req["action"] == "changes" { Ok(json!({"devices":["phone"]})) }
            else { Err(fail("模拟网络中断")) }
        }).is_err());
        assert_eq!(watch.versions["phone"], "v1");
        assert!(watch.fetch_changes(|_| Ok(json!({"devices":["desktop"]}))).is_err());
    }

    #[test]
    fn incoming_phone_membership_and_removal_reach_desktop_without_an_upload() {
        let (_dir, service) = fixture("supabase");
        let target = catalog::hash(b"asmr_one|1234");
        let key = format!("library|{target}|");
        let mut watch = initial();
        for (seq, keep) in [(1, true), (2, false)] {
            let before = format!("v{seq}");
            let after = format!("v{}", seq + 1);
            let mut calls = Vec::new();
            let (updated, incoming) = watch.fetch_changes(|req| {
                let action = req["action"].as_str().unwrap();
                calls.push(action.to_owned());
                match action {
                    "changes" => {
                        assert_eq!(req["versions"]["phone"], before);
                        Ok(json!({"devices":["phone"]}))
                    }
                    "select" => {
                        assert_eq!(req["device"], "phone");
                        Ok(json!({"device_id":"phone","updated_at":after,"sync_data":{
                            "schema":1,"records":{},
                            "onlineWorks":{(target.clone()):{"sourceId":"1234","title":"测试收藏","rating":"SAFE"}},
                            "libraryRecords":{(key.clone()):[{"device":"phone","seq":seq,"clock":seq,
                                "context":{"phone":seq-1},"value":keep}]}
                        }}))
                    }
                    _ => panic!("receiving must not upload"),
                }
            }).unwrap().unwrap();
            assert_eq!(calls, ["changes", "select"]);
            for _ in 0..2 { service.exchange_local(Some(&incoming), None).unwrap(); }
            let count = service.db.with_conn(|c| Ok(c.query_row(
                "SELECT count(*) FROM collected_works JOIN work_sources USING(work_id) WHERE source_work_id='1234'",
                [], |r| r.get::<_, i64>(0))?)).unwrap();
            assert_eq!(count, i64::from(keep));
            assert!(service.journal_summary().unwrap().1.is_empty());
            assert_eq!(updated.versions["phone"], after);
            watch = updated;
        }
    }
}
