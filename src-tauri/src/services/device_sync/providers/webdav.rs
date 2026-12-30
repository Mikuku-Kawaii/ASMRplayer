use super::{
    bytes, fail, filename, http, merge, payload, save, snapshot_name, AppResult, Client, Document,
    OAuth, SyncProvider, Url, Value, LIMIT,
};
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;

const FILE: &str = "asmr-player-sync-v1.json";

const FOLDER: &str = "ASMRplayer";

// Saved accounts retain their original file URL. Resolve it on every sync so
// old bindings and new connections follow exactly the same folder rule.
fn sync_folder(file: &Url) -> Url {
    let base = file.join(".").unwrap();
    if base
        .path()
        .trim_end_matches('/')
        .rsplit('/')
        .next()
        .is_some_and(|last| last.eq_ignore_ascii_case(FOLDER))
    {
        base
    } else {
        base.join("ASMRplayer/").unwrap()
    }
}

#[derive(Deserialize)]
struct Listing {
    response: Vec<DavEntry>,
}

#[derive(Deserialize)]
struct DavEntry {
    href: String,
    status: Option<String>,
    #[serde(default)]
    propstat: Vec<PropStatus>,
}

#[derive(Deserialize)]
struct PropStatus {
    status: String,
}

fn snapshot_names(data: &[u8]) -> AppResult<BTreeSet<String>> {
    // Parse the response structure, never request the (possibly absolute)
    // URLs in href. Only known basenames are resolved against our own folder.
    #[derive(Deserialize)]
    enum Root {
        #[serde(rename = "multistatus")]
        Multi(Listing),
    }
    let Root::Multi(list) =
        quick_xml::de::from_reader(data).map_err(|_| fail("WebDAV 目录格式无效"))?;
    if list.response.is_empty() {
        return Err(fail("WebDAV 目录读取不完整"));
    }
    let mut names = BTreeSet::new();
    for entry in list.response {
        if entry.href.trim().is_empty()
            || entry
                .status
                .iter()
                .chain(entry.propstat.iter().map(|p| &p.status))
                .any(|s| s.split_whitespace().nth(1) != Some("200"))
        {
            return Err(fail("WebDAV 目录读取不完整"));
        }
        let name = entry.href.trim().rsplit('/').next().unwrap_or_default();
        if name == FILE || snapshot_name(name) {
            names.insert(name.to_owned());
        }
    }
    Ok(names)
}

fn folder_error(code: u16, action: &str) -> crate::domain::AppError {
    if code == 401 {
        return fail("WebDAV 认证失败（HTTP 401），请检查 WebDAV 用户名和密码或应用密码");
    }
    fail(format!(
        "WebDAV {action}失败（HTTP {code}），请检查同步文件夹和读写权限"
    ))
}

fn create_folder(client: &Client, account: &Account, url: &Url) -> AppResult<()> {
    let code = client
        .request(reqwest::Method::from_bytes(b"MKCOL").unwrap(), url.clone())
        .basic_auth(&account.username, Some(&account.password))
        .send()
        .map_err(|_| fail("无法创建 WebDAV 同步文件夹，请检查网络"))?
        .status()
        .as_u16();
    // A concurrent client may already have created it. The caller must recheck.
    if !matches!(code, 200 | 201 | 204 | 405 | 409) {
        return Err(folder_error(code, "创建 ASMRplayer 文件夹"));
    }
    Ok(())
}

// None means that directory listing is explicitly unsupported. Authentication,
// malformed listings and transient failures must never trigger a different write mode.
fn list_snapshots(
    client: &Client,
    account: &Account,
    url: &Url,
    create: bool,
) -> AppResult<Option<BTreeSet<String>>> {
    let read = || {
        client
            .request(
                reqwest::Method::from_bytes(b"PROPFIND").unwrap(),
                url.clone(),
            )
            .basic_auth(&account.username, Some(&account.password))
            .header("Depth", "1")
            .header("Cache-Control", "no-cache")
            .header("Content-Type", "application/xml; charset=utf-8")
            .body(r#"<propfind xmlns="DAV:"><prop><resourcetype/></prop></propfind>"#)
            .send()
            .map_err(|_| fail("无法连接 WebDAV，请检查地址和网络"))
    };
    let mut response = read()?;
    match response.status().as_u16() {
        405 | 501 => return Ok(None),
        404 if !create => return Ok(Some(BTreeSet::new())),
        404 => {
            drop(response);
            create_folder(client, account, url)?;
            response = read()?;
        }
        _ => {}
    }
    if response.status().as_u16() != 207 {
        return Err(folder_error(response.status().as_u16(), "目录读取"));
    }
    snapshot_names(&bytes(response, 4 * 1024 * 1024)?).map(Some)
}

#[derive(Serialize, Deserialize)]
struct Account {
    url: String,
    username: String,
    password: String,
}
impl Account {
    fn file(&self) -> AppResult<Url> {
        let mut base = Url::parse(self.url.trim().trim_end_matches('/'))
            .map_err(|_| fail("请输入 WebDAV HTTPS 文件夹地址"))?;
        if base.scheme() != "https"
            || base.host_str().is_none()
            || !base.username().is_empty()
            || base.password().is_some()
            || base.query().is_some()
            || base.fragment().is_some()
        {
            return Err(fail("WebDAV 地址需要使用 HTTPS，账号和密码请分别填写"));
        }
        if self.username.trim().is_empty()
            || self.username.contains(':')
            || self.password.is_empty()
        {
            return Err(fail("请填写 WebDAV 用户名和密码"));
        }
        base.path_segments_mut()
            .map_err(|_| fail("无效的 WebDAV 文件夹"))?
            .pop_if_empty()
            .push(FILE);
        Ok(base)
    }
}

pub(super) struct WebDavProvider;
fn read_file(
    client: &Client,
    account: &Account,
    file: &Url,
    doc: &mut Document,
    listed: bool,
) -> AppResult<Option<String>> {
    let response = client
        .get(file.clone())
        .basic_auth(&account.username, Some(&account.password))
        .header("Cache-Control", "no-cache")
        .send()
        .map_err(|_| fail("无法连接 WebDAV，请检查地址和网络"))?;
    if !listed && response.status().as_u16() == 404 {
        return Ok(None);
    }
    if response.status().as_u16() != 200 {
        return Err(folder_error(response.status().as_u16(), "读取同步文件"));
    }
    let tag = response
        .headers()
        .get("ETag")
        .and_then(|v| v.to_str().ok())
        .unwrap_or_default()
        .to_owned();
    merge(doc, &bytes(response, LIMIT)?)?;
    Ok(Some(tag))
}

fn read_listing(
    client: &Client,
    a: &Account,
    folder: &Url,
    names: BTreeSet<String>,
    doc: &mut Document,
) -> AppResult<()> {
    for name in names {
        read_file(client, a, &folder.join(&name).unwrap(), doc, true)?;
    }
    Ok(())
}

// The provider interface carries a revision only for conditional, shared-file
// writes. "*" denotes a new shared file. None always means a device snapshot.
fn shared_revision(
    client: &Client,
    a: &Account,
    folder: &Url,
    doc: &mut Document,
) -> AppResult<String> {
    match read_file(client, a, &folder.join(FILE).unwrap(), doc, false)? {
        None => Ok("*".into()),
        Some(tag) if tag.len() >= 2 && tag.starts_with('"') && tag.ends_with('"') => Ok(tag),
        _ => Err(fail("WebDAV 不支持列目录，更新共享文件需要强 ETag")),
    }
}

fn fetch(
    client: &Client,
    a: &Account,
    file: &Url,
    doc: &mut Document,
) -> AppResult<Option<String>> {
    let folder = sync_folder(file);
    let base = file.join(".").unwrap();
    if let Some(names) = list_snapshots(client, a, &folder, true)? {
        if names.is_empty() && base != folder {
            // On the first sync import either legacy layout from the supplied
            // directory. Never create, overwrite or delete anything there.
            if let Some(old) = list_snapshots(client, a, &base, false)? {
                read_listing(client, a, &base, old, doc)?;
            } else {
                read_file(client, a, file, doc, false)?;
            }
        }
        read_listing(client, a, &folder, names, doc)?;
        Ok(None)
    } else {
        let revision = shared_revision(client, a, &folder, doc)?;
        if revision == "*" && base != folder {
            read_file(client, a, file, doc, false)?;
        }
        Ok(Some(revision))
    }
}

fn put(
    client: &Client,
    account: &Account,
    file: &Url,
    device: &str,
    doc: &Document,
    revision: Option<&str>,
) -> AppResult<bool> {
    let folder = sync_folder(file);
    let request = if let Some(tag) = revision {
        let header = if tag == "*" {
            "If-None-Match"
        } else {
            "If-Match"
        };
        client.put(folder.join(FILE).unwrap()).header(header, tag)
    } else {
        let name = filename(device);
        if !snapshot_name(&name) {
            return Err(fail("同步设备编号无效"));
        }
        client.put(folder.join(&name).unwrap())
    };
    let r = request
        .basic_auth(&account.username, Some(&account.password))
        .header("Content-Type", "application/json")
        .body(payload(doc)?)
        .send()
        .map_err(|_| fail("无法写入 WebDAV，请检查网络"))?;
    let code = r.status().as_u16();
    if revision == Some("*") && matches!(code, 404 | 409) {
        // GET cannot distinguish a missing file from a missing directory.
        // Re-read before the next conditional PUT, including after a creation race.
        create_folder(client, account, &folder)?;
        return Ok(false);
    }
    if code == 412 {
        return Ok(false);
    }
    if !matches!(code, 200 | 201 | 204) {
        return Err(folder_error(code, "写入同步文件"));
    }
    Ok(true)
}
fn account(value: &str) -> AppResult<Account> {
    serde_json::from_str(value).map_err(|_| fail("请重新绑定 WebDAV"))
}
fn check_access(client: &Client, account: &Account, file: &Url) -> AppResult<()> {
    let folder = sync_folder(file);
    if list_snapshots(client, account, &folder, true)?.is_none() {
        shared_revision(client, account, &folder, &mut Document::default())?;
    }
    Ok(())
}
impl SyncProvider for WebDavProvider {
    fn oauth(&self) -> Option<&OAuth> {
        None
    }
    fn login(&self, entry: &keyring::Entry, input: &Value) -> AppResult<()> {
        let a: Account = serde_json::from_value(input.clone())
            .map_err(|_| fail("请填写 WebDAV 地址、用户名和密码"))?;
        check_access(&http::client()?, &a, &a.file()?)?;
        save(
            entry,
            &serde_json::to_string(&a).map_err(|_| fail("无法保存 WebDAV 配置"))?,
        )
    }
    fn download_sync_data(
        &self,
        c: &Client,
        t: &str,
        _: &str,
        doc: &mut Document,
    ) -> AppResult<Option<String>> {
        let a = account(t)?;
        fetch(c, &a, &a.file()?, doc)
    }
    fn upload_sync_data(
        &self,
        c: &Client,
        t: &str,
        device: &str,
        doc: &Document,
        rev: Option<&str>,
    ) -> AppResult<()> {
        let a = account(t)?;
        if !put(c, &a, &a.file()?, device, doc, rev)? {
            return Err(fail("远端资料已更新，请重试"));
        }
        Ok(())
    }
    fn exchange_sync_data(
        &self,
        c: &Client,
        t: &str,
        device: &str,
        doc: &mut Document,
        prepare: &dyn Fn(&mut Document) -> AppResult<()>,
    ) -> AppResult<()> {
        let a = account(t)?;
        exchange_prepared(c, &a, &a.file()?, device, doc, prepare)
    }
}
#[cfg(test)]
fn exchange(c: &Client, a: &Account, url: &Url, device: &str, doc: &mut Document) -> AppResult<()> {
    exchange_prepared(c, a, url, device, doc, &|_| Ok(()))
}
fn exchange_prepared(c: &Client, a: &Account, url: &Url, device: &str, doc: &mut Document,
                     prepare: &dyn Fn(&mut Document) -> AppResult<()>) -> AppResult<()> {
    for _ in 0..3 {
        let rev = fetch(c, a, url, doc)?;
        prepare(doc)?;
        if put(c, a, url, device, doc, rev.as_deref())? {
            return Ok(());
        }
    }
    Err(fail("其他设备正在更新 WebDAV 文件，请稍后同步"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use wiremock::{
        matchers::{header, method, path},
        Mock, MockServer, ResponseTemplate,
    };
    const DEVICE: &str = "783f3c16-62be-420d-bcc4-41297873fb20";
    const PEER: &str = "asmr-sync-v1-2911994d-3d81-49e1-9ae0-fab40460f33e.json";

    #[test]
    fn app_folder_preserves_server_port_encoded_path_and_explicit_location() {
        for (address, target) in [
            ("https://example.test", "https://example.test/ASMRplayer/"),
            (
                "https://box.test:9443/fs/a%20b///",
                "https://box.test:9443/fs/a%20b/ASMRplayer/",
            ),
            (
                "https://cloud.test/存储/ASMRplayer",
                "https://cloud.test/存储/ASMRplayer/",
            ),
            (
                "https://example.test/ASMRplayer-copy/",
                "https://example.test/ASMRplayer-copy/ASMRplayer/",
            ),
        ] {
            let account = Account {
                url: address.into(),
                username: "user".into(),
                password: "fixture".into(),
            };
            assert_eq!(
                sync_folder(&account.file().unwrap()),
                Url::parse(target).unwrap()
            );
        }
    }

    #[tokio::test]
    async fn empty_child_imports_old_files_without_writing_to_parent() {
        let server = MockServer::start().await;
        for (directory, contents) in [
            ("/team/ASMRplayer/", String::new()),
            ("/team/", format!("<response><href>/team/{FILE}</href></response><response><href>/team/{PEER}</href></response>")),
        ] {
            Mock::given(|req: &wiremock::Request| req.method.as_str() == "PROPFIND")
                .and(path(directory))
                .respond_with(ResponseTemplate::new(207).set_body_string(format!(
                    r#"<multistatus xmlns="DAV:"><response><href>{directory}</href></response>{contents}</multistatus>"#
                ))).expect(1).mount(&server).await;
        }
        for name in [FILE, PEER] {
            Mock::given(method("GET"))
                .and(path(format!("/team/{name}")))
                .respond_with(ResponseTemplate::new(200).set_body_json(Document::default()))
                .expect(1)
                .mount(&server)
                .await;
        }
        Mock::given(method("PUT"))
            .and(path(format!("/team/ASMRplayer/{}", filename(DEVICE))))
            .respond_with(ResponseTemplate::new(201))
            .expect(1)
            .mount(&server)
            .await;
        let addr = *server.address();
        tokio::task::spawn_blocking(move || {
            let (client, a, file) = dav_fixture(addr, "/team/");
            exchange(&client, &a, &file, DEVICE, &mut Document::default()).unwrap();
        })
        .await
        .unwrap();
        assert_eq!(server.received_requests().await.unwrap().len(), 5);
    }

    #[tokio::test]
    async fn no_listing_creates_on_missing_parent_then_retries_conditionally() {
        let server = MockServer::start().await;
        let shared = format!("/ASMRplayer/{FILE}");
        for (index, (verb, status)) in [
            ("PROPFIND", 501),
            ("GET", 404),
            ("PUT", 409),
            ("MKCOL", 201),
            ("PROPFIND", 501),
            ("GET", 404),
            ("PUT", 201),
        ]
        .into_iter()
        .enumerate()
        {
            let target = if matches!(verb, "MKCOL" | "PROPFIND") {
                "/ASMRplayer/"
            } else {
                &shared
            };
            let mut mock = Mock::given(move |req: &wiremock::Request| req.method.as_str() == verb)
                .and(path(target));
            if verb == "PUT" {
                mock = mock.and(header("If-None-Match", "*"));
            }
            mock.respond_with(ResponseTemplate::new(status))
                .up_to_n_times(1)
                .expect(1)
                .with_priority(index as u8 + 1)
                .mount(&server)
                .await;
        }
        let addr = *server.address();
        tokio::task::spawn_blocking(move || {
            let (client, a, file) = dav_fixture(addr, "/ASMRplayer");
            exchange(&client, &a, &file, DEVICE, &mut Document::default()).unwrap();
        })
        .await
        .unwrap();
    }

    #[test]
    fn reject_partial_or_malformed_listing() {
        for xml in [
            "<html/>",
            "<multistatus/>",
            "<multistatus><response><href>/dav/</href><status>HTTP/1.1 507 Insufficient Storage</status></response></multistatus>",
        ] {
            assert!(snapshot_names(xml.as_bytes()).is_err());
        }
    }

    fn dav_fixture(addr: std::net::SocketAddr, path: &str) -> (Client, Account, Url) {
        let client = Client::builder()
            .no_proxy()
            .resolve("files.example.test", addr)
            .build()
            .unwrap();
        let account = Account {
            url: format!("https://files.example.test:{}{path}", addr.port()),
            username: "a".into(),
            password: "b".into(),
        };
        let mut file = account.file().unwrap();
        // Wiremock runs on loopback over plain HTTP, after real input validation.
        file.set_scheme("http").unwrap();
        (client, account, file)
    }

    #[tokio::test]
    async fn any_webdav_endpoint_creates_the_app_folder_and_rechecks_it() {
        const TARGET: &str = "/dav/ASMRplayer/";
        let cases: &[(&str, &str, &[u16], bool)] = &[
            ("/dav", TARGET, &[404, 201, 207], true),
            ("/dav/", TARGET, &[404, 405, 207], true),
            ("/", "/ASMRplayer/", &[404, 409, 207], true),
            (
                "/remote.php/dav/files/user",
                "/remote.php/dav/files/user/ASMRplayer/",
                &[404, 201, 207],
                true,
            ),
            (
                "/webdav/ASMRplayer",
                "/webdav/ASMRplayer/",
                &[404, 201, 207],
                true,
            ),
            ("/dav/", TARGET, &[404, 405, 404], false),
            ("/dav/", TARGET, &[404, 403], false),
            ("/dav/", TARGET, &[401], false),
            ("/dav/", TARGET, &[403], false),
            ("/dav/other", "/dav/other/ASMRplayer/", &[207], true),
            (TARGET, TARGET, &[207], true),
        ];
        for &(input, target, codes, success) in cases {
            let server = MockServer::start().await;
            for (index, &code) in codes.iter().enumerate() {
                let verb = if index == 1 { "MKCOL" } else { "PROPFIND" };
                Mock::given(move |req: &wiremock::Request| req.method.as_str() == verb)
                    .and(path(target))
                    .and(header("Authorization", "Basic YTpi"))
                    .respond_with(ResponseTemplate::new(code).set_body_string(format!(
                        r#"<multistatus xmlns="DAV:"><response><href>{target}</href></response></multistatus>"#
                    )))
                    .up_to_n_times(1)
                    .expect(1)
                    .with_priority(index as u8 + 1)
                    .mount(&server)
                    .await;
            }
            let addr = *server.address();
            let result = tokio::task::spawn_blocking(move || {
                let (client, account, file) = dav_fixture(addr, input);
                check_access(&client, &account, &file)
            })
            .await
            .unwrap();
            assert_eq!(result.is_ok(), success, "{input} {codes:?} {result:?}");
            if codes[0] == 401 {
                assert!(result
                    .unwrap_err()
                    .message
                    .contains("用户名和密码或应用密码"));
            }
            assert_eq!(server.received_requests().await.unwrap().len(), codes.len());
        }
    }

    #[tokio::test]
    async fn reads_legacy_and_peer_but_only_updates_own_snapshot() {
        let server = MockServer::start().await;
        let listing = format!(
            r#"<D:multistatus xmlns:D="DAV:">
          <D:response><D:href>/dav/ASMRplayer/</D:href><D:propstat><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>
          <D:response><D:href>/dav/ASMRplayer/{FILE}</D:href></D:response>
          <D:response><D:href>https://other.invalid/dav/ASMRplayer/{PEER}</D:href></D:response>
          <D:response><D:href>/dav/ASMRplayer/other.json</D:href></D:response>
        </D:multistatus>"#
        );
        Mock::given(|req: &wiremock::Request| req.method.as_str() == "PROPFIND")
            .and(path("/dav/ASMRplayer/"))
            .and(header("Depth", "1"))
            .respond_with(ResponseTemplate::new(207).set_body_string(listing))
            .expect(2)
            .mount(&server)
            .await;
        for file in [FILE, PEER] {
            Mock::given(method("GET"))
                .and(path(format!("/dav/ASMRplayer/{file}")))
                .respond_with(
                    ResponseTemplate::new(200)
                        .insert_header("etag", "W/\"weak\"")
                        .set_body_json(Document::default()),
                )
                .expect(1)
                .mount(&server)
                .await;
        }
        Mock::given(method("PUT"))
            .and(path(format!("/dav/ASMRplayer/{}", filename(DEVICE))))
            .respond_with(ResponseTemplate::new(201))
            .expect(1)
            .mount(&server)
            .await;
        let addr = *server.address();
        tokio::task::spawn_blocking(move || {
            let (client, account, url) = dav_fixture(addr, "/dav/");
            check_access(&client, &account, &url).unwrap();
            exchange(&client, &account, &url, DEVICE, &mut Document::default()).unwrap();
            assert!(put(
                &client,
                &account,
                &url,
                "../invalid",
                &Document::default(),
                None
            )
            .is_err());
        })
        .await
        .unwrap();
    }
    #[tokio::test]
    async fn a_multistatus_does_not_confirm_a_successful_put() {
        let server = MockServer::start().await;
        Mock::given(method("PUT"))
            .respond_with(ResponseTemplate::new(207))
            .expect(1)
            .mount(&server)
            .await;
        let url = Url::parse(&format!("{}/ASMRplayer/{FILE}", server.uri())).unwrap();
        tokio::task::spawn_blocking(move || {
            let account = Account {
                url: url.to_string(),
                username: "fixture".into(),
                password: "fixture".into(),
            };
            assert!(put(
                &http::client().unwrap(),
                &account,
                &url,
                DEVICE,
                &Document::default(),
                None,
            )
            .is_err());
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn concurrent_create_reloads_and_updates_with_matching_etag() {
        let server = MockServer::start().await;
        Mock::given(|req: &wiremock::Request| req.method.as_str() == "PROPFIND")
            .and(path("/ASMRplayer/"))
            .respond_with(ResponseTemplate::new(405))
            .expect(2)
            .mount(&server)
            .await;
        Mock::given(method("GET"))
            .and(path(format!("/ASMRplayer/{FILE}")))
            .respond_with(ResponseTemplate::new(404))
            .up_to_n_times(1)
            .expect(1)
            .with_priority(1)
            .mount(&server)
            .await;
        Mock::given(method("GET"))
            .and(path(format!("/ASMRplayer/{FILE}")))
            .respond_with(
                ResponseTemplate::new(200)
                    .insert_header("etag", "\"new\"")
                    .set_body_json(Document::default()),
            )
            .expect(1)
            .with_priority(2)
            .mount(&server)
            .await;
        Mock::given(method("PUT"))
            .and(header("If-None-Match", "*"))
            .respond_with(ResponseTemplate::new(412))
            .expect(1)
            .mount(&server)
            .await;
        Mock::given(method("PUT"))
            .and(header("If-Match", "\"new\""))
            .respond_with(ResponseTemplate::new(204))
            .expect(1)
            .mount(&server)
            .await;
        let url = Url::parse(&format!("{}/ASMRplayer/{FILE}", server.uri())).unwrap();
        tokio::task::spawn_blocking(move || {
            exchange(
                &http::client().unwrap(),
                &Account {
                    url: "https://example.org/dav".into(),
                    username: "fixture".into(),
                    password: "fixture".into(),
                },
                &url,
                "fixture",
                &mut Document::default(),
            )
        })
        .await
        .unwrap()
        .unwrap();
    }
}
