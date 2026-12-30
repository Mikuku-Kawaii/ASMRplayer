use super::{day, options};
use crate::db::Database;
use chrono::{Local, TimeZone};
use std::sync::atomic::Ordering;
use std::time::Instant;

#[derive(Default)]
pub struct ListeningClock {
    enabled: bool,
    epoch: u64,
    previous: Option<Instant>,
    id: String,
    pending: i64,
    date: i64,
}
impl ListeningClock {
    pub fn new(db: &Database) -> Self {
        Self {
            enabled: options(db).is_ok_and(|c| c.enabled),
            ..Self::default()
        }
    }
    pub fn set(&mut self, enabled: bool) {
        *self = Self {
            enabled,
            ..Self::default()
        };
    }
    fn write(&mut self, db: &Database, finished: bool) {
        if !self.id.is_empty() && (self.pending > 0 || finished) {
            let written=db.with_conn(|c|{
                if self.epoch != db.daily_clock_epoch.load(Ordering::Relaxed) {
                    return Ok(false);
                }
                c.execute("INSERT INTO daily_listening VALUES(?1,?2,0,?3,?4)
                 ON CONFLICT(version_id,day,estimated) DO UPDATE SET
                 elapsed_ms=elapsed_ms+excluded.elapsed_ms,finished=max(finished,excluded.finished)",
                 rusqlite::params![self.id,self.date,self.pending,finished])?;
                Ok(true)
            });
            if matches!(written, Ok(true)) {
                db.local_change(crate::db::LocalChange::Position);
            }
        }
        self.pending = 0;
    }
    pub fn tick(
        &mut self,
        db: &Database,
        id: Option<&str>,
        playing: bool,
        flush: bool,
        finished: bool,
    ) {
        if !self.enabled {
            return;
        }
        let epoch = db.daily_clock_epoch.load(Ordering::Relaxed);
        if epoch != self.epoch {
            self.set(true);
            self.epoch = epoch;
        }
        let instant = Instant::now();
        let wall = Local::now();
        let date = day(wall);
        let id = id.unwrap_or("");
        if self.id != id {
            self.write(db, false);
            self.id = id.to_owned();
            self.previous = None;
            self.date = date;
        }
        if let Some(last) = self.previous.take() {
            let elapsed = instant.duration_since(last).as_millis() as i64;
            // An absent clock for several seconds means suspension or a stalled engine.
            let mut delta = if elapsed <= 6000 { elapsed } else { 0 };
            if date != self.date {
                if let Some(boundary) = Local
                    .from_local_datetime(&wall.date_naive().and_hms_opt(6, 0, 0).unwrap())
                    .earliest()
                {
                    let after = (wall - boundary).num_milliseconds().clamp(0, delta);
                    self.pending += delta - after;
                    delta = after;
                }
                self.write(db, false);
            }
            self.pending += delta;
        }
        self.date = date;
        if playing && !finished && !id.is_empty() {
            self.previous = Some(instant)
        }
        if flush || finished || !playing || self.pending >= 5000 {
            self.write(db, finished)
        }
    }
}
