//! Authorized, seekable libmpv input for a single preloaded audio stream.
//! No listening socket, disk cache, playback URL in the synthetic URI, or
//! second player. Only a validated partial response can be spliced to a tail.
use super::libmpv_ffi::mpv_handle;
use parking_lot::Mutex;
use reqwest::{header, Client, Response, StatusCode};
use std::{
    ffi::{c_char, c_int, c_void, CStr},
    panic::{catch_unwind, AssertUnwindSafe},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    time::Duration,
};
use tokio::sync::{mpsc, watch};

pub(crate) type Target = (String, Vec<(String, String)>);

fn request(client: &Client, target: &Target) -> reqwest::RequestBuilder {
    let mut req = client.get(&target.0);
    for (name, value) in &target.1 {
        req = req.header(name, value);
    }
    req.header(header::ACCEPT_ENCODING, "identity")
}

fn range(response: &Response, start: u64) -> Option<(u64, u64)> {
    if response.status() != StatusCode::PARTIAL_CONTENT {
        return None;
    }
    let text = response
        .headers()
        .get(header::CONTENT_RANGE)?
        .to_str()
        .ok()?;
    let (bounds, size) = text.strip_prefix("bytes ")?.split_once('/')?;
    let (first, last) = bounds.split_once('-')?;
    let last = last.parse::<u64>().ok()?;
    let size = size.parse::<u64>().ok()?;
    (first.parse::<u64>().ok()? == start && start <= last && last < size && size <= i64::MAX as u64)
        .then_some((last, size))
}

fn validator(response: &Response) -> Option<header::HeaderValue> {
    response
        .headers()
        .get(header::ETAG)
        .filter(|e| !e.as_bytes().starts_with(b"W/"))
        .or_else(|| response.headers().get(header::LAST_MODIFIED))
        .cloned()
}

pub(crate) struct CachedAudio {
    pub(crate) prefix: Arc<[u8]>,
    total: u64,
    client: Client,
    target: Target,
    validator: Option<header::HeaderValue>,
    runtime: tokio::runtime::Handle,
    failed: AtomicBool,
}

// Even when the server ignores Range we can still meter a bounded sample.
// Never present a truncated 200 as a complete file.
pub(crate) async fn read_prefix(
    client: &Client,
    target: &Target,
    limit: usize,
    cancel: &AtomicBool,
) -> Option<(Arc<[u8]>, Option<Arc<CachedAudio>>)> {
    if limit == 0 || cancel.load(Ordering::Acquire) {
        return None;
    }
    let mut response = request(client, target)
        .timeout(Duration::from_secs(10))
        .header(header::RANGE, format!("bytes=0-{}", limit - 1))
        .send()
        .await
        .ok()?;
    let (end, total) = match response.status() {
        StatusCode::OK => (None, response.content_length()),
        StatusCode::PARTIAL_CONTENT => {
            let (last, size) = range(&response, 0)?;
            (Some(last + 1), Some(size))
        }
        _ => return None,
    };
    let mut bytes = Vec::with_capacity(limit);
    while bytes.len() < limit {
        if cancel.load(Ordering::Acquire) {
            return None;
        }
        let Some(chunk) = response.chunk().await.ok()? else {
            break;
        };
        bytes.extend_from_slice(&chunk[..chunk.len().min(limit - bytes.len())]);
    }
    if bytes.is_empty() || cancel.load(Ordering::Acquire) {
        return None;
    }
    let prefix: Arc<[u8]> = bytes.into();
    let n = prefix.len() as u64;
    let reusable = total
        .filter(|&size| size == n || (size > n && end.is_some_and(|end| end >= n)))
        .map(|total| {
            Arc::new(CachedAudio {
                prefix: prefix.clone(),
                total,
                client: client.clone(),
                target: target.clone(),
                validator: validator(&response),
                runtime: tokio::runtime::Handle::current(),
                failed: AtomicBool::new(false),
            })
        });
    Some((prefix, reusable))
}

impl CachedAudio {
    // mpv can seek during probing. A dropped receiver abandons the old HTTP
    // range immediately. The bounded channel applies backpressure on pause.
    fn tail(
        self: &Arc<Self>,
        offset: u64,
        mut cancel: watch::Receiver<bool>,
    ) -> mpsc::Receiver<Vec<u8>> {
        let (tx, rx) = mpsc::channel(3);
        let audio = self.clone();
        self.runtime.spawn(async move {
            if *cancel.borrow() {
                return;
            }
            tokio::select! {
                _ = cancel.changed() => {},
                _ = tx.closed() => {},
                _ = audio.transfer(offset, &tx) => {},
            }
        });
        rx
    }

    async fn transfer(&self, mut pos: u64, tx: &mpsc::Sender<Vec<u8>>) -> Option<()> {
        const WAIT: Duration = Duration::from_secs(15);
        while pos < self.total {
            let mut req =
                request(&self.client, &self.target).header(header::RANGE, format!("bytes={pos}-"));
            if let Some(value) = self.validator.clone() {
                req = req.header(header::IF_RANGE, value);
            }
            let mut response = tokio::time::timeout(WAIT, req.send()).await.ok()?.ok()?;
            let (last, size) = range(&response, pos)?;
            if size != self.total
                || self
                    .validator
                    .as_ref()
                    .zip(validator(&response).as_ref())
                    .is_some_and(|(a, b)| a != b)
            {
                return None;
            }
            while pos <= last {
                let chunk = tokio::time::timeout(WAIT, response.chunk())
                    .await
                    .ok()?
                    .ok()??;
                if chunk.is_empty() || chunk.len() as u64 > last + 1 - pos {
                    return None;
                }
                pos += chunk.len() as u64;
                tx.send(chunk.to_vec()).await.ok()?;
            }
        }
        Some(())
    }
}

#[derive(Default)]
struct Reader {
    pos: u64,
    rx: Option<mpsc::Receiver<Vec<u8>>>,
    pending: Vec<u8>,
    consumed: usize,
}

struct Stream {
    audio: Arc<CachedAudio>,
    reader: Mutex<Reader>,
    cancel: watch::Sender<bool>,
}

impl Stream {
    fn new(audio: Arc<CachedAudio>) -> Self {
        Self {
            audio,
            reader: Mutex::default(),
            cancel: watch::channel(false).0,
        }
    }

    #[cfg(test)]
    fn read(&self, out: &mut [u8]) -> i64 {
        self.read_into(out.len(), |data| out[..data.len()].copy_from_slice(data))
    }

    fn read_into(&self, max: usize, write: impl FnOnce(&[u8])) -> i64 {
        let mut reader = self.reader.lock();
        if *self.cancel.borrow() {
            return -1;
        }
        if reader.pos >= self.audio.total || max == 0 {
            return 0;
        }
        let prefix_size = self.audio.prefix.len() as u64;
        let offset = reader.pos.max(prefix_size);
        if offset < self.audio.total && reader.rx.is_none() {
            reader.rx = Some(self.audio.tail(offset, self.cancel.subscribe()));
        }
        let n = if reader.pos < prefix_size {
            let src = &self.audio.prefix[reader.pos as usize..];
            let n = max.min(src.len());
            write(&src[..n]);
            n
        } else {
            if reader.consumed >= reader.pending.len() {
                let Some(chunk) = reader.rx.as_mut().and_then(|rx| rx.blocking_recv()) else {
                    if !*self.cancel.borrow() {
                        self.audio.failed.store(true, Ordering::Release);
                    }
                    return -1;
                };
                reader.pending = chunk;
                reader.consumed = 0;
            }
            let n = max.min(reader.pending.len() - reader.consumed);
            write(&reader.pending[reader.consumed..reader.consumed + n]);
            reader.consumed += n;
            n
        };
        reader.pos += n as u64;
        n as i64
    }

    fn seek(&self, offset: i64) -> i64 {
        if offset < 0 || offset as u64 > self.audio.total || *self.cancel.borrow() {
            return -1;
        }
        let mut reader = self.reader.lock();
        let pos = offset as u64;
        // Retain an untouched continuation if both positions are inside the prefix.
        if pos != reader.pos && pos.max(reader.pos) > self.audio.prefix.len() as u64 {
            *reader = Reader::default();
        }
        reader.pos = pos;
        offset
    }
}

// Layout and ownership follow mpv/stream_cb.h. The slot stays alive until
// mpv_terminate_destroy returns. Each open owns its cookie through close.
// Cancellation can race with a blocking read and never takes the reader lock.
#[repr(C)]
pub(super) struct StreamInfo {
    cookie: *mut c_void,
    read: unsafe extern "C" fn(*mut c_void, *mut c_char, u64) -> i64,
    seek: unsafe extern "C" fn(*mut c_void, i64) -> i64,
    size: unsafe extern "C" fn(*mut c_void) -> i64,
    close: unsafe extern "C" fn(*mut c_void),
    cancel: unsafe extern "C" fn(*mut c_void),
}

pub(super) type Register = unsafe extern "C" fn(
    *mut mpv_handle,
    *const c_char,
    *mut c_void,
    unsafe extern "C" fn(*mut c_void, *mut c_char, *mut StreamInfo) -> c_int,
) -> c_int;

#[derive(Default)]
pub(super) struct Slot(Mutex<Option<(String, Arc<CachedAudio>)>>);

impl Slot {
    pub(super) unsafe fn register(ctx: *mut mpv_handle, register: Register) -> Option<Arc<Self>> {
        let slot = Arc::new(Self::default());
        let rc = unsafe {
            register(
                ctx,
                c"asmrbuffer".as_ptr(),
                Arc::as_ptr(&slot).cast_mut().cast(),
                open,
            )
        };
        (rc >= 0).then_some(slot)
    }

    pub(super) fn install(&self, entry: Option<Arc<CachedAudio>>) -> Option<String> {
        let mut slot = self.0.lock();
        *slot = entry.map(|audio| {
            (
                format!("asmrbuffer://{}/audio", uuid::Uuid::new_v4()),
                audio,
            )
        });
        slot.as_ref().map(|(uri, _)| uri.clone())
    }

    pub(super) fn failed(&self) -> bool {
        self.0
            .lock()
            .as_ref()
            .is_some_and(|(_, audio)| audio.failed.load(Ordering::Acquire))
    }
}

unsafe extern "C" fn open(data: *mut c_void, uri: *mut c_char, info: *mut StreamInfo) -> c_int {
    catch_unwind(AssertUnwindSafe(|| {
        if data.is_null() || uri.is_null() || info.is_null() {
            return -13;
        }
        let slot = unsafe { &*data.cast::<Slot>() }.0.lock();
        let Some((expected, audio)) = slot.as_ref() else {
            return -13;
        };
        if unsafe { CStr::from_ptr(uri) }.to_bytes() != expected.as_bytes() {
            return -13;
        }
        let cookie = Box::into_raw(Box::new(Stream::new(audio.clone()))).cast();
        unsafe {
            info.write(StreamInfo {
                cookie,
                read,
                seek,
                size,
                close,
                cancel,
            })
        };
        0
    }))
    .unwrap_or(-13)
}

unsafe extern "C" fn read(cookie: *mut c_void, out: *mut c_char, len: u64) -> i64 {
    catch_unwind(AssertUnwindSafe(|| {
        if out.is_null() || len > isize::MAX as u64 {
            return -1;
        }
        let stream = unsafe { &*cookie.cast::<Stream>() };
        // mpv supplies writable, potentially uninitialized memory. Only write
        // the returned portion. Never form a Rust slice over the whole buffer.
        stream.read_into(len as usize, |data| unsafe {
            std::ptr::copy_nonoverlapping(data.as_ptr(), out.cast(), data.len())
        })
    }))
    .unwrap_or(-1)
}

unsafe extern "C" fn seek(cookie: *mut c_void, pos: i64) -> i64 {
    catch_unwind(AssertUnwindSafe(|| {
        unsafe { &*cookie.cast::<Stream>() }.seek(pos)
    }))
    .unwrap_or(-1)
}

unsafe extern "C" fn size(cookie: *mut c_void) -> i64 {
    unsafe { &*cookie.cast::<Stream>() }.audio.total as i64
}

unsafe extern "C" fn cancel(cookie: *mut c_void) {
    unsafe { &*cookie.cast::<Stream>() }
        .cancel
        .send_replace(true);
}

unsafe extern "C" fn close(cookie: *mut c_void) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        drop(unsafe { Box::from_raw(cookie.cast::<Stream>()) })
    }));
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::player::{MpvController, MpvEvent};
    use serde_json::json;
    use wiremock::{
        matchers::{header, method},
        Mock, MockServer, ResponseTemplate,
    };
    const MP3: &[u8] = include_bytes!("../../../tests/fixtures/audio/stereo_lr_check.mp3");
    const CUT: usize = 32_768;

    async fn fixture(server: &MockServer) -> Arc<CachedAudio> {
        Mock::given(method("GET"))
            .and(header("range", "bytes=0-32767"))
            .and(header("x-playback", "fixture"))
            .respond_with(
                ResponseTemplate::new(206)
                    .insert_header("Content-Range", format!("bytes 0-32767/{}", MP3.len()))
                    .insert_header("ETag", "\"version-1\"")
                    .set_body_bytes(MP3[..CUT].to_vec()),
            )
            .expect(1)
            .mount(server)
            .await;
        read_prefix(
            &Client::builder().no_proxy().build().unwrap(),
            &(server.uri(), vec![("x-playback".into(), "fixture".into())]),
            CUT,
            &AtomicBool::new(false),
        )
        .await
        .unwrap()
        .1
        .unwrap()
    }

    fn tail() -> Mock {
        Mock::given(method("GET"))
            .and(header("range", "bytes=32768-"))
            .and(header("if-range", "\"version-1\""))
            .and(header("x-playback", "fixture"))
            .respond_with(
                ResponseTemplate::new(206)
                    .insert_header(
                        "Content-Range",
                        format!("bytes 32768-{}/{}", MP3.len() - 1, MP3.len()),
                    )
                    .insert_header("ETag", "\"version-1\"")
                    .set_body_bytes(MP3[CUT..].to_vec()),
            )
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn cached_stream_is_byte_exact_across_range_boundary_and_seeks() {
        let server = MockServer::start().await;
        tail().expect(1).mount(&server).await;
        let audio = fixture(&server).await;
        tokio::task::spawn_blocking(move || {
            let stream = Stream::new(audio);
            let mut dst = vec![0; MP3.len()];
            let mut pos = 0;
            while pos < dst.len() {
                let n = stream.read(&mut dst[pos..]);
                assert!(n > 0);
                pos += n as usize;
            }
            assert_eq!(dst, MP3);
            assert_eq!(stream.read(&mut dst), 0);
            assert_eq!(stream.seek(-1), -1);
            assert_eq!(stream.seek(41), 41);
            assert_eq!(stream.seek(0), 0);
        })
        .await
        .unwrap();
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn real_mpv_opens_private_stream_and_reads_only_the_continuation() {
        let server = MockServer::start().await;
        tail().mount(&server).await;
        let audio = fixture(&server).await;
        let (tx, mut rx) = mpsc::unbounded_channel();
        let ctrl = MpvController::new(tx);
        ctrl.load_with_prefix(&server.uri(), &[], false, 0.0, "", Some(audio.clone()))
            .await
            .unwrap();
        tokio::time::timeout(Duration::from_secs(8), async {
            loop {
                match rx.recv().await {
                    Some(MpvEvent::TimePosChanged(t)) if t > 0.0 => break,
                    Some(MpvEvent::EndFile { reason, .. }) => {
                        panic!("end before playback: {reason}")
                    }
                    None => panic!("player stopped"),
                    _ => {}
                }
            }
        })
        .await
        .unwrap();
        let path = ctrl.command(json!(["get_property", "path"])).await.unwrap();
        assert!(path.as_str().unwrap().starts_with("asmrbuffer://"));
        ctrl.seek_absolute_ms(7000).await.unwrap();
        tokio::time::timeout(Duration::from_secs(5), async {
            while !matches!(rx.recv().await, Some(MpvEvent::TimePosChanged(pos)) if pos >= 7.0) {}
        })
        .await
        .unwrap();
        assert!(!audio.failed.load(Ordering::Acquire));
        ctrl.shutdown().await;
        let requests = server.received_requests().await.unwrap();
        assert!(requests.len() >= 2);
        assert!(requests
            .iter()
            .skip(1)
            .all(|r| r.headers["range"] == "bytes=32768-"));
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn cancelling_a_stalled_continuation_unblocks_the_demuxer_without_a_false_error() {
        let server = MockServer::start().await;
        let audio = fixture(&server).await;
        Mock::given(method("GET"))
            .and(header("range", "bytes=32768-"))
            .respond_with(ResponseTemplate::new(503).set_delay(Duration::from_secs(8)))
            .mount(&server)
            .await;
        let stream = Arc::new(Stream::new(audio));
        assert_eq!(stream.seek(CUT as i64), CUT as i64);
        let reader = stream.clone();
        let task = tokio::task::spawn_blocking(move || reader.read(&mut [0; 512]));
        tokio::time::timeout(Duration::from_secs(3), async {
            while server.received_requests().await.unwrap().len() < 2 {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .unwrap();
        stream.cancel.send_replace(true);
        let result = tokio::time::timeout(Duration::from_secs(1), task)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(result, -1);
        assert_eq!(stream.seek(0), -1);
        assert!(!stream.audio.failed.load(Ordering::Acquire));
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn mismatched_tail_is_never_played_as_the_same_recording() {
        let server = MockServer::start().await;
        let audio = fixture(&server).await;
        Mock::given(method("GET"))
            .and(header("range", "bytes=32768-"))
            .respond_with(ResponseTemplate::new(200).set_body_bytes(MP3.to_vec()))
            .mount(&server)
            .await;
        tokio::task::spawn_blocking(move || {
            let stream = Stream::new(audio);
            assert_eq!(stream.seek(CUT as i64), CUT as i64);
            assert_eq!(stream.read(&mut [0; 64]), -1);
            assert!(stream.audio.failed.load(Ordering::Acquire));
        })
        .await
        .unwrap();
    }
}
