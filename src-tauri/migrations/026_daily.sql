-- Device-local. Do not mix with portable settings or user playlists.
CREATE TABLE daily_documents (name TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE daily_listening (
    version_id TEXT NOT NULL,
    day INTEGER NOT NULL,
    estimated INTEGER NOT NULL,
    elapsed_ms INTEGER NOT NULL,
    finished INTEGER NOT NULL,
    PRIMARY KEY(version_id,day,estimated)
);
