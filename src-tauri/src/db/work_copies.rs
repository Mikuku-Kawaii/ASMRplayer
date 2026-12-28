use crate::domain::{AppResult, OnlineCopy, WorkSummary};
use crate::services::library::extract_work_code;
use rusqlite::Connection;
use std::collections::{HashMap, HashSet};

#[derive(Eq, Ord, PartialEq, PartialOrd)]
struct AudioFile {
    directory: String,
    title: String,
    format: String,
    bytes: i64,
}

// Only inspect tracks for candidate pairs. Each version can have both an
// online source and its download. Count those once and reject conflicting
// sizes, partial matches, ambiguous paths and pending version associations.
fn inventory(conn: &Connection, id: &str, imported: bool) -> AppResult<Option<Vec<AudioFile>>> {
    let mut query = conn.prepare_cached(
        "SELECT t.logical_dir_path, t.title, MIN(lower(m.format)), MIN(NULLIF(m.byte_size,0)),
                v.association_state='confirmed'
                AND MIN(lower(m.format))=MAX(lower(m.format))
                AND MIN(NULLIF(m.byte_size,0))=MAX(NULLIF(m.byte_size,0))
                AND MIN((m.source_kind='local_imported')=?2)
         FROM tracks t LEFT JOIN track_versions v ON v.track_id=t.id
         LEFT JOIN media_sources m ON m.version_id=v.id
         WHERE t.work_id=?1 GROUP BY t.id,v.id",
    )?;
    let mut rows = query.query(rusqlite::params![id, imported])?;
    let mut files = Vec::new();
    while let Some(row) = rows.next()? {
        if row.get::<_, Option<bool>>(4)? != Some(true) {
            return Ok(None);
        }
        let file = AudioFile {
            directory: row.get(0)?,
            title: row.get(1)?,
            format: row.get(2)?,
            bytes: row.get(3)?,
        };
        if file.title.is_empty() || file.format.is_empty() || file.bytes <= 0 {
            return Ok(None);
        }
        files.push(file);
    }
    files.sort_unstable();
    let ambiguous = files
        .windows(2)
        .any(|pair| pair[0].directory == pair[1].directory && pair[0].title == pair[1].title);
    Ok((!files.is_empty() && !ambiguous).then_some(files))
}

pub(super) fn fold_copies(conn: &Connection, works: &mut Vec<WorkSummary>) -> AppResult<()> {
    if !works.iter().any(|w| w.has_local_imported) {
        return Ok(());
    }
    let mut groups = HashMap::<String, Vec<usize>>::new();
    for (index, work) in works.iter().enumerate() {
        let Some(code) = work.rj_code.as_deref() else {
            continue;
        };
        groups
            .entry(code.trim().to_ascii_uppercase())
            .or_default()
            .push(index);
    }
    let mut hidden = HashSet::new();
    for (code, indices) in groups {
        let [first, second] = indices.as_slice() else {
            continue;
        };
        let (local, online) = if works[*first].has_local_imported {
            (*first, *second)
        } else {
            (*second, *first)
        };
        let (import, remote) = (&works[local], &works[online]);
        if !import.has_local_imported
            || import.has_online
            || remote.has_local_imported
            || !remote.has_online
            || import.is_collected != remote.is_collected
            || extract_work_code(&code).as_ref() != Some(&code)
            || code[2..].bytes().all(|digit| digit == b'0')
        {
            continue;
        }
        let Some(files) = inventory(conn, &import.id, true)? else {
            continue;
        };
        if inventory(conn, &remote.id, false)?.as_ref() != Some(&files) {
            continue;
        }
        // Keep the imported entry as the stable target for opening and syncing
        // metadata. Swap it into the first sort position without copying covers.
        works.swap(*first, local);
        let (before, after) = works.split_at_mut(*second);
        let (card, remote) = (&mut before[*first], &after[0]);
        let resume = remote.last_played_at > card.last_played_at;
        card.online_copy = Some(OnlineCopy {
            id: remote.id.clone(),
            favorite: !card.is_favorite && remote.is_favorite,
            downloaded: remote.has_downloaded,
            resume,
        });
        if resume {
            card.last_played_at.clone_from(&remote.last_played_at);
            card.last_version_id.clone_from(&remote.last_version_id);
            card.last_position_ms = remote.last_position_ms;
            card.last_track_title.clone_from(&remote.last_track_title);
            card.listening_status = remote.listening_status;
            card.is_listened = remote.is_listened;
        }
        card.is_favorite |= remote.is_favorite;
        hidden.insert(remote.id.clone());
    }
    works.retain(|work| !hidden.contains(&work.id));
    Ok(())
}

#[cfg(test)]
mod tests {
    use crate::db::Database;
    use tempfile::{tempdir, TempDir};

    fn paired_library() -> (TempDir, Database) {
        let temp = tempdir().unwrap();
        let db =
            Database::open_and_migrate(&temp.path().join("d"), &temp.path().join("c")).unwrap();
        db.with_conn(|conn| {
            conn.execute_batch(
                "INSERT INTO works(id,title,rj_code,created_at,updated_at) VALUES
                   ('import','同步后的作品','RJ012345','1','1'),('web','旧作品名称','RJ012345','1','2');
                 INSERT INTO collected_works VALUES('import','1'),('web','2');
                 INSERT INTO work_sources(id,work_id,provider,source_work_id,refreshed_at)
                   VALUES('ws','web','asmr_one','12345','now');
                 INSERT INTO tracks(id,work_id,title,logical_dir_path,sort_key,created_at) VALUES
                   ('t1','import','01.mp3','mp3','1','1'),('t2','import','01.wav','wav','2','1'),
                   ('t3','web','01.wav','wav','1','2'),('t4','web','01.mp3','mp3','2','2');
                 INSERT INTO track_versions(id,track_id,created_at) VALUES
                   ('v1','t1','1'),('v2','t2','1'),('v3','t3','2'),('v4','t4','2');
                 INSERT INTO media_sources(id,version_id,source_kind,format,byte_size,created_at,updated_at) VALUES
                   ('s1','v1','local_imported','mp3',100,'1','1'),('s2','v2','local_imported','wav',200,'1','1'),
                   ('s3','v3','online_provider','wav',200,'2','2'),('s4','v4','online_provider','mp3',100,'2','2'),
                   ('s5','v3','local_downloaded','wav',200,'2','2'),('s6','v4','local_downloaded','mp3',100,'2','2');"
            )?;
            Ok(())
        }).unwrap();
        (temp, db)
    }

    #[test]
    fn identical_import_and_download_share_a_card_but_keep_both_timelines() {
        let (_temp, db) = paired_library();
        db.toggle_favorite("web").unwrap();
        db.save_playback_position("v3", 32100, false, true).unwrap();
        db.add_bookmark("v1", 5000, "local").unwrap();
        for filter in ["all", "local"] {
            let cards = db.list_works(filter, None).unwrap();
            assert_eq!(cards.len(), 1);
            let card = &cards[0];
            assert_eq!(card.id, "import");
            assert_eq!(card.title, "同步后的作品");
            assert!(card.is_favorite && card.has_local_imported);
            assert_eq!(card.last_version_id.as_deref(), Some("v3"));
            assert_eq!(card.last_position_ms, Some(32100));
            let copy = card.online_copy.as_ref().unwrap();
            assert!(copy.resume && copy.favorite && copy.downloaded);
            assert_eq!(copy.id, "web");
        }
        assert_eq!(db.list_works("favorites", None).unwrap()[0].id, "web");
        assert_eq!(
            db.list_works("all", Some("旧作品名称")).unwrap()[0].id,
            "web"
        );
        assert_eq!(
            db.playlist_work_summaries(&["web".into(), "import".into()])
                .unwrap()
                .len(),
            2
        );
        assert_eq!(db.get_work_detail("import").unwrap().tracks.len(), 2);
        assert_eq!(db.get_work_detail("web").unwrap().tracks.len(), 2);
        assert_eq!(
            db.list_bookmarks(Some("import"), None).unwrap()[0].version_id,
            "v1"
        );
        db.save_playback_position("v1", 7000, false, true).unwrap();
        let recent = db.list_works("recent", None).unwrap();
        assert_eq!(recent.len(), 1);
        assert_eq!(recent[0].last_version_id.as_deref(), Some("v1"));
        assert!(!recent[0].online_copy.as_ref().unwrap().resume);
        db.toggle_collected("web").unwrap();
        assert!(db.list_works("all", None).unwrap()[0].online_copy.is_none());
        assert_eq!(
            db.get_work_detail("web").unwrap().last_position_ms,
            Some(32100)
        );
    }

    #[test]
    fn incomplete_or_ambiguous_matches_keep_separate_cards() {
        let (_temp, db) = paired_library();
        for sql in [
            "UPDATE works SET rj_code='BJ012345' WHERE id='web'",
            "UPDATE works SET rj_code=NULL",
            "UPDATE tracks SET logical_dir_path='other' WHERE id='t1'",
            "UPDATE tracks SET title='other.mp3' WHERE id='t1'",
            "UPDATE media_sources SET byte_size=201 WHERE id='s2'",
            "UPDATE media_sources SET byte_size=NULL WHERE id='s1'",
            "UPDATE media_sources SET byte_size=101 WHERE id='s6'",
            "UPDATE media_sources SET format='flac' WHERE id='s2'",
            "UPDATE track_versions SET association_state='pending_confirm' WHERE id='v4'",
            "DELETE FROM tracks WHERE id='t2'",
            "UPDATE media_sources SET source_kind='local_imported' WHERE id IN ('s3','s4','s5','s6')",
        ] {
            db.with_conn(|conn| {
                conn.execute_batch("SAVEPOINT fixture")?;
                conn.execute_batch(sql)?;
                Ok(())
            }).unwrap();
            assert_eq!(db.list_works("all", None).unwrap().len(), 2, "{sql}");
            db.with_conn(|conn| {
                conn.execute_batch("ROLLBACK TO fixture; RELEASE fixture")?;
                Ok(())
            }).unwrap();
        }
    }
}
