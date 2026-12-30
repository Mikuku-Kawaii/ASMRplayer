use super::*;
use chrono::TimeZone;
use tempfile::tempdir;
use wiremock::matchers::method;
use wiremock::{Mock, MockServer, ResponseTemplate};

fn library(db: &Database) {
    db.with_conn(|c| {
        for i in 0..=8 {
            let id = format!("w{i}");
            c.execute("INSERT INTO works(id,title,rj_code,tags_json,created_at,updated_at)
                VALUES(?1,?1,'RJ0000'||?1,'[\"耳かき\"]','now','now')",[&id])?;
            c.execute("INSERT INTO tracks(id,work_id,title,logical_dir_path,sort_key,created_at)
                VALUES(?1,?1,'测试音轨','wav','1','now')",[&id])?;
            c.execute("INSERT INTO track_versions(id,track_id,duration_ms,created_at)
                VALUES(?1,?1,60000,'now')",[&id])?;
            c.execute("INSERT INTO media_sources(id,version_id,source_kind,format,byte_size,created_at,updated_at)
                VALUES(?1,?1,'local_imported','wav',200,'now','now')",[&id])?;
        }
        c.execute_batch("INSERT INTO track_versions(id,track_id,duration_ms,created_at) VALUES('alt','w0',60000,'now');
            INSERT INTO playback_positions(version_id,position_ms,updated_at) VALUES
             ('w0',35000,datetime('now')), ('alt',90000,datetime('now'));")?;
        Ok(())
    }).unwrap();
}

#[test]
fn source_ids_join_aliases_without_multiplying_preference() {
    let mut tags = TagIndex::default();
    tags.rows
        .insert("17".into(), ("睡眠導入".into(), "助眠".into()));
    tags.build();
    assert_eq!(tags.names(vec!["睡眠導入".into(), "助眠".into()]), ["助眠"]);
    assert_eq!(tags.raw("助眠"), "睡眠導入");
}

#[test]
fn cutoff_is_six_local() {
    let at = Local.with_ymd_and_hms(2026, 12, 29, 6, 0, 0).unwrap();
    assert_eq!(day(at), day(at - chrono::Duration::seconds(1)) + 1);
    assert_eq!(day(at), day(at + chrono::Duration::hours(17)));
}

#[tokio::test]
async fn offline_feedback_and_reset_are_independent_of_user_data() {
    let dir = tempdir().unwrap();
    let db = Database::open_and_migrate(&dir.path().join("d"), &dir.path().join("c")).unwrap();
    let provider = AsmrOneProvider::new(db.clone());
    library(&db);
    assert!(generate(&db, &provider, false).await.is_err());
    let mut opt = Options {
        enabled: true,
        count: 6,
        ..Options::default()
    };
    configure(&db, &opt, false).unwrap();
    opt.enabled = false;
    configure(&db, &opt, false).unwrap();
    opt.enabled = true;
    configure(&db, &opt, false).unwrap();
    let aggregate = || {
        db.with_conn(|c| {
            Ok(c.query_row(
                "SELECT coalesce(sum(elapsed_ms),0) FROM daily_listening",
                [],
                |r| r.get::<_, i64>(0),
            )?)
        })
        .unwrap()
    };
    assert_eq!(aggregate(), 60000);
    let initial = generate(&db, &provider, true).await.unwrap();
    assert_eq!(initial["items"].as_array().unwrap().len(), 6);
    assert!(initial["items"]
        .as_array()
        .unwrap()
        .iter()
        .all(|i| i["workId"] != "w0"));
    let mut args = initial.clone();
    args["key"] = initial["items"][1]["key"].clone();
    let after = act(&db, &provider, "reject", &args).unwrap();
    assert_ne!(after["items"][1], initial["items"][1]);
    assert_eq!(after["items"][2], initial["items"][2]);
    assert!(act(&db, &provider, "reject", &args).is_err());
    args["kind"] = json!("tag");
    args["value"] = json!("掏耳");
    act(&db, &provider, "reason", &args).unwrap();
    assert_eq!(
        settings(&db, &provider).unwrap()["feedback"][0]["value"],
        "掏耳"
    );
    assert_eq!(act(&db, &provider, "undo", &args).unwrap(), initial);
    assert_eq!(generate(&db, &provider, true).await.unwrap(), initial);
    act(&db, &provider, "reject", &args).unwrap();
    act(&db, &provider, "restore", &args).unwrap();
    assert_eq!(settings(&db, &provider).unwrap()["feedback"], json!([]));
    configure(&db, &opt, true).unwrap();
    configure(&db, &opt, false).unwrap();
    assert_eq!(aggregate(), 0);
    assert!(db.list_playlists().unwrap().is_empty());
    assert_eq!(
        db.with_conn(|c| Ok(c
            .query_row("SELECT COUNT(*) FROM playback_positions", [], |r| r
                .get::<_, i64>(0))?))
            .unwrap(),
        2
    );
}

#[tokio::test]
async fn concurrent_opens_share_one_request_sequence_and_stop_on_rate_limit() {
    let server = MockServer::start().await;
    let dir = tempdir().unwrap();
    let db = Database::open_and_migrate(&dir.path().join("d"), &dir.path().join("c")).unwrap();
    let provider = AsmrOneProvider::new(db.clone());
    provider.set_api_base(&server.uri()).unwrap();
    configure(
        &db,
        &Options {
            enabled: true,
            ..Options::default()
        },
        false,
    )
    .unwrap();
    let works: Vec<_> = (1..=12)
        .map(|i| {
            json!({"id":i,"title":format!("测试 {i}"),"tags":[{"name":"雨声"}],"vas":[],
        "circle":{"name":""},"nsfw":i==1,"rate_average_2dp":4.81})
        })
        .collect();
    Mock::given(method("GET"))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({
            "works":works,"pagination":{"currentPage":1,"pageSize":20,"totalCount":12}
        })))
        .up_to_n_times(1)
        .mount(&server)
        .await;
    Mock::given(method("GET"))
        .respond_with(ResponseTemplate::new(429))
        .mount(&server)
        .await;
    let (a, b) = tokio::join!(
        generate(&db, &provider, false),
        generate(&db, &provider, false)
    );
    let a = a.unwrap();
    assert_eq!(a, b.unwrap());
    assert_eq!(a["offline"], false);
    assert_eq!(a["items"].as_array().unwrap().len(), 11);
    assert_eq!(a["items"][0]["score"], 4.81);
    assert!(a["items"]
        .as_array()
        .unwrap()
        .iter()
        .all(|item| item["adult"] == false));
    assert_eq!(server.received_requests().await.unwrap().len(), 2);
    provider.set_nsfw_enabled(true).unwrap();
    assert!(selected(&db, &provider, &a).is_err());
}
