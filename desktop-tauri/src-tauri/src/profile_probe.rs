#![cfg(windows)]

use crate::vpn_engine::{assign_kill_on_close_job, EphemeralFile, WindowsJob};
use crate::vpn_selector::prepare_config;
use serde::Serialize;
use serde_json::Value;
use std::{
    fs,
    os::windows::process::CommandExt,
    path::Path,
    process::{Child, Command, Stdio},
    sync::{Arc, Mutex},
    thread,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

const CREATE_NO_WINDOW: u32 = 0x08000000;
const MAX_CONCURRENT_PROBES: usize = 4;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ProfileProbeResult {
    index: usize,
    delay_ms: Option<u64>,
}

fn spawn_probe(command: &mut Command) -> Result<(Child, WindowsJob), String> {
    let mut child = command
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .creation_flags(CREATE_NO_WINDOW)
        .spawn()
        .map_err(|error| format!("Не удалось запустить проверку профилей: {error}"))?;

    // The updater can close Warpy while the probe still holds sing-box.exe open.
    match assign_kill_on_close_job(&child) {
        Ok(job) => Ok((child, job)),
        Err(error) => {
            let _ = child.kill();
            let _ = child.wait();
            Err(error)
        }
    }
}

pub(crate) fn run(core: &Path, config: &str) -> Result<Vec<ProfileProbeResult>, String> {
    let mut value: Value = serde_json::from_str(config)
        .map_err(|error| format!("Некорректная конфигурация: {error}"))?;
    if let Some(root) = value.as_object_mut() {
        root.remove("inbounds");
    }
    let (prepared, control) = prepare_config(&value.to_string())?;
    let control = control.ok_or_else(|| "В конфигурации нет профилей".to_string())?;
    let tags = control.outbounds();
    let stamp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    let config_path = std::env::temp_dir().join(format!("warpy-profile-probe-{stamp}.json"));
    fs::write(&config_path, prepared)
        .map_err(|error| format!("Не удалось подготовить проверку профилей: {error}"))?;

    let config_file = EphemeralFile(config_path);
    let (mut child, _job) =
        spawn_probe(Command::new(core).args(["run", "-c"]).arg(&config_file.0))?;
    control.wait_until_ready(Duration::from_secs(5))?;
    drop(config_file);
    let mut pending = tags
        .into_iter()
        .filter_map(|tag| {
            let index = tag
                .strip_prefix("profile-")?
                .parse::<usize>()
                .ok()?
                .checked_sub(1)?;
            Some((index, tag))
        })
        .collect::<Vec<_>>();
    pending.sort_by_key(|(index, _)| std::cmp::Reverse(*index));
    let queue = Arc::new(Mutex::new(pending));
    let results = Arc::new(Mutex::new(Vec::new()));
    thread::scope(|scope| {
        for _ in 0..MAX_CONCURRENT_PROBES {
            let queue = Arc::clone(&queue);
            let results = Arc::clone(&results);
            let control = control.clone();
            scope.spawn(move || {
                while let Some((index, tag)) = queue.lock().ok().and_then(|mut values| values.pop())
                {
                    let delay_ms = control.probe_outbound(&tag).ok();
                    if let Ok(mut values) = results.lock() {
                        values.push(ProfileProbeResult { index, delay_ms });
                    }
                }
            });
        }
    });
    let _ = child.kill();
    let _ = child.wait();

    let mut values = Arc::try_unwrap(results)
        .map_err(|_| "Не удалось завершить проверку профилей".to_string())?
        .into_inner()
        .map_err(|_| "Не удалось получить результаты проверки".to_string())?;
    values.sort_by_key(|item| item.index);
    Ok(values)
}

#[test]
fn closing_probe_job_stops_pending_check() {
    let (mut child, job) =
        spawn_probe(Command::new(r"C:\Windows\System32\ping.exe").args(["-n", "10", "127.0.0.1"]))
            .unwrap();
    assert!(child.try_wait().unwrap().is_none());
    let started = std::time::Instant::now();
    drop(job);
    child.wait().unwrap();
    assert!(started.elapsed() < Duration::from_secs(2));
}
