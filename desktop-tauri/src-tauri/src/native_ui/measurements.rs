use super::{measurement_client, Message, Sender};
use serde_json::json;
use std::{
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc,
    },
    time::{Duration, Instant},
};

const MIN_UPLOAD_BYTES: usize = 8 * 1024;
const MAX_UPLOAD_BYTES: usize = 8 * 1024 * 1024;

pub(super) async fn ping() -> Result<f64, String> {
    let url = format!(
        "https://speed.cloudflare.com/__down?bytes=1024&health={}",
        super::controller::unix()
    );
    ping_urls(&url, "https://www.google.com/generate_204").await
}

async fn ping_urls(url: &str, fallback: &str) -> Result<f64, String> {
    tokio::time::timeout(Duration::from_secs(3), async {
        let client = measurement_client().map_err(|e| e.to_string())?;
        let start = Instant::now();
        if let Ok(response) = client
            .get(url)
            .timeout(Duration::from_millis(1500))
            .header("Cache-Control", "no-store")
            .send()
            .await
        {
            if response.status().is_success()
                && response.bytes().await.is_ok_and(|body| body.len() == 1024)
            {
                return Ok(start.elapsed().as_secs_f64() * 1000.0);
            }
        }
        let start = Instant::now();
        let response = client
            .get(fallback)
            .header("Cache-Control", "no-store")
            .send()
            .await
            .map_err(|e| e.to_string())?;
        if response.status().as_u16() == 204 {
            Ok(start.elapsed().as_secs_f64() * 1000.0)
        } else {
            Err(format!("HTTP {}", response.status()))
        }
    })
    .await
    .map_err(|_| "Network measurement timed out".to_string())?
}

fn median(samples: &mut [f64]) -> Option<f64> {
    if samples.len() < 3 {
        return None;
    }
    samples.sort_by(f64::total_cmp);
    Some(if samples.len().is_multiple_of(2) {
        (samples[samples.len() / 2 - 1] + samples[samples.len() / 2]) / 2.0
    } else {
        samples[samples.len() / 2]
    })
}

async fn acknowledged_upload(
    client: &reqwest::Client,
    url: String,
    size: usize,
    finish_at: Instant,
) -> Result<Option<usize>, String> {
    let response = tokio::time::timeout_at(tokio::time::Instant::from_std(finish_at), async {
        let mut response = client
            .post(&url)
            .body(vec![0; size])
            .send()
            .await?
            .error_for_status()?;
        if !response.status().is_success() || response.url().as_str() != url {
            return Ok(None);
        }
        while response.chunk().await?.is_some() {}
        Ok::<_, reqwest::Error>(Some(size))
    })
    .await;
    response.map_or(Ok(None), |result| result.map_err(|error| error.to_string()))
}

#[derive(Clone, Copy)]
enum Transfer {
    Download(&'static str),
    Upload,
}

async fn transfer(sender: &Sender, generation: u64, direction: Transfer) -> Result<f64, String> {
    let upload = matches!(direction, Transfer::Upload);
    let prefix = match direction {
        Transfer::Upload => "https://speed.cloudflare.com/__up?",
        Transfer::Download(url) => url,
    };
    let client = measurement_client().map_err(|e| e.to_string())?;
    let start = Instant::now();
    let measure_at = start + Duration::from_secs(1);
    let finish_at = measure_at + Duration::from_secs(5);
    let bytes = Arc::new(AtomicU64::new(0));
    let mut workers = tokio::task::JoinSet::new();
    for stream in 0..4 {
        let client = client.clone();
        let bytes = bytes.clone();
        workers.spawn(async move {
            let mut upload_size = MIN_UPLOAD_BYTES;
            while Instant::now() < finish_at {
                let url = format!("{prefix}stream={stream}&run={}", super::controller::unix());
                if upload {
                    // A locally buffered body may still be in flight when the stage ends.
                    let request_at = Instant::now();
                    let Some(confirmed) =
                        acknowledged_upload(&client, url, upload_size, finish_at).await?
                    else {
                        break;
                    };
                    let now = Instant::now();
                    if request_at >= measure_at && now < finish_at {
                        bytes.fetch_add(confirmed as u64, Ordering::Relaxed);
                    }
                    let elapsed = now.duration_since(request_at);
                    if elapsed < Duration::from_millis(400) {
                        upload_size = (upload_size * 2).min(MAX_UPLOAD_BYTES);
                    } else if elapsed > Duration::from_millis(800) {
                        upload_size = (upload_size / 2).max(MIN_UPLOAD_BYTES);
                    }
                    continue;
                }
                let mut response = client
                    .get(url)
                    .header("Cache-Control", "no-store")
                    .send()
                    .await
                    .map_err(|e| e.to_string())?;
                if !response.status().is_success() {
                    return Err(format!("HTTP {}", response.status()));
                }
                while let Some(chunk) = response.chunk().await.map_err(|e| e.to_string())? {
                    if Instant::now() >= measure_at && Instant::now() < finish_at {
                        bytes.fetch_add(chunk.len() as u64, Ordering::Relaxed);
                    }
                }
            }
            Ok::<(), String>(())
        });
    }
    collect_transfer(sender, generation, upload, measure_at, bytes, workers).await
}

async fn collect_transfer(
    sender: &Sender,
    generation: u64,
    upload: bool,
    measure_at: Instant,
    bytes: Arc<AtomicU64>,
    mut workers: tokio::task::JoinSet<Result<(), String>>,
) -> Result<f64, String> {
    let finish_at = measure_at + Duration::from_secs(5);
    let stage = if upload { "UPLOAD" } else { "DOWNLOAD" };
    let mut interval = tokio::time::interval(Duration::from_millis(150));
    loop {
        tokio::select! {
            _ = tokio::time::sleep_until(tokio::time::Instant::from_std(finish_at)) => break,
            _ = interval.tick() => {
                let seconds = Instant::now().saturating_duration_since(measure_at).as_secs_f64();
                let mbps = bytes.load(Ordering::Relaxed) as f64*8.0/seconds.max(0.1)/1_000_000.0;
                sender.send(Message::Event("native://speed-progress".into(),json!({"generation":generation,"stage":stage,"value":mbps})));
            }
            result = workers.join_next(), if !workers.is_empty() => {
                match result {
                    Some(Ok(Err(error))) if workers.is_empty() && bytes.load(Ordering::Relaxed) == 0 => return Err(error),
                    Some(Err(error)) => return Err(error.to_string()),
                    Some(Ok(_)) | None => {},
                }
                if workers.is_empty() { break; }
            }
        }
    }
    // JoinSet aborts all owned streams both at stage completion and on cancellation.
    drop(workers);
    let count = bytes.load(Ordering::Relaxed);
    if count == 0 {
        return Err(if upload {
            "No upload was acknowledged during measurement"
        } else {
            "No traffic received during measurement"
        }
        .into());
    }
    Ok(count as f64 * 8.0 / 5.0 / 1_000_000.0)
}

pub(super) async fn speedtest(sender: Sender, generation: u64) {
    sender.send(Message::Event(
        "native://speed-progress".into(),
        json!({"generation":generation,"stage":"PING","value":0}),
    ));
    let mut samples = Vec::new();
    for _ in 0..5 {
        if let Ok(sample) = ping().await {
            samples.push(sample);
        }
    }
    let latency = median(&mut samples);
    let mut down = None;
    for url in [
        "https://speed.cloudflare.com/__down?bytes=100000000&",
        "https://proof.ovh.net/files/100Mb.dat?",
    ] {
        down = transfer(&sender, generation, Transfer::Download(url))
            .await
            .ok();
        if down.is_some() {
            break;
        }
    }
    let up = transfer(&sender, generation, Transfer::Upload).await.ok();
    sender.send(Message::Event(
        "native://speed-result".into(),
        json!({"generation":generation,"result":[down,up,latency]}),
    ));
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        io::{BufRead, BufReader, Read, Write},
        net::TcpListener,
        sync::mpsc,
        thread,
    };

    #[test]
    fn stalled_ping_does_not_consume_the_fallback_budget_or_inflate_its_latency() {
        let stalled = TcpListener::bind("127.0.0.1:0").unwrap();
        let primary = format!("http://{}/", stalled.local_addr().unwrap());
        let backup = TcpListener::bind("127.0.0.1:0").unwrap();
        let fallback = format!("http://{}/", backup.local_addr().unwrap());
        let server = thread::spawn(move || {
            let (mut socket, _) = backup.accept().unwrap();
            let mut line = String::new();
            BufReader::new(&socket).read_line(&mut line).unwrap();
            socket
                .write_all(b"HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n")
                .unwrap();
        });
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        let latency = runtime.block_on(ping_urls(&primary, &fallback)).unwrap();
        assert!(latency < 1000.0);
        server.join().unwrap();
    }

    #[test]
    fn one_failed_stream_does_not_discard_the_other_streams() {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        runtime.block_on(async {
            let sender = Sender {
                queue: mpsc::channel().0,
                hwnd: Default::default(),
            };
            for upload in [true, false] {
                let mut workers = tokio::task::JoinSet::new();
                let bytes = Arc::new(AtomicU64::new(0));
                let received = bytes.clone();
                workers.spawn(async { Err("connection reset".to_owned()) });
                workers.spawn(async move {
                    tokio::task::yield_now().await;
                    received.fetch_add(625_000, Ordering::Relaxed);
                    Ok(())
                });
                let start = Instant::now() - Duration::from_millis(4800);
                assert_eq!(
                    collect_transfer(&sender, 1, upload, start, bytes, workers).await,
                    Ok(1.0)
                );
            }
        });
    }

    #[test]
    fn latency_requires_successful_samples_and_uses_the_median() {
        assert_eq!(median(&mut [12.0, 999.0]), None);
        assert_eq!(median(&mut [999.0, 31.0, 30.0, 29.0, 32.0]), Some(31.0));
        assert_eq!(median(&mut [50.0, 10.0, 30.0, 20.0]), Some(25.0));
    }

    #[test]
    fn sending_the_body_does_not_count_until_the_server_acknowledges_it() {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let client = reqwest::Client::builder().no_proxy().build().unwrap();
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        for acknowledge in [true, false] {
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let url = format!("http://{}/__up", listener.local_addr().unwrap());
            let (release, held) = mpsc::channel();
            let server = thread::spawn(move || {
                let (mut socket, _) = listener.accept().unwrap();
                socket
                    .set_read_timeout(Some(Duration::from_secs(2)))
                    .unwrap();
                let mut reader = BufReader::new(&mut socket);
                let mut length = None;
                loop {
                    let mut line = String::new();
                    assert!(reader.read_line(&mut line).unwrap() > 0);
                    if let Some(value) = line.strip_prefix("content-length:") {
                        length = Some(value.trim().parse::<usize>().unwrap());
                    }
                    if line == "\r\n" {
                        break;
                    }
                }
                assert_eq!(length, Some(MIN_UPLOAD_BYTES));
                reader.read_exact(&mut [0; MIN_UPLOAD_BYTES]).unwrap();
                if acknowledge {
                    socket
                        .write_all(b"HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n")
                        .unwrap();
                } else {
                    // Keep the connection open until the client times out.
                    held.recv_timeout(Duration::from_secs(3)).unwrap();
                }
            });
            let result = runtime.block_on(acknowledged_upload(
                &client,
                url,
                MIN_UPLOAD_BYTES,
                Instant::now() + Duration::from_secs(1),
            ));
            let _ = release.send(());
            server.join().unwrap();
            assert_eq!(result.unwrap(), acknowledge.then_some(MIN_UPLOAD_BYTES));
        }
    }
}
