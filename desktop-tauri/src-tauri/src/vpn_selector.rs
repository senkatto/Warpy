#![cfg(windows)]

use serde_json::{json, Value};
use std::{
    collections::BTreeSet,
    fmt,
    io::{Read, Write},
    net::{Ipv4Addr, SocketAddr, TcpListener, TcpStream},
    ptr,
    time::Duration,
};
use windows_sys::Win32::Security::Cryptography::{
    BCryptGenRandom, BCRYPT_USE_SYSTEM_PREFERRED_RNG,
};

const SELECTOR_TAG: &str = "proxy";
const CONTROLLER_TIMEOUT: Duration = Duration::from_secs(2);
const PROBE_TIMEOUT_MS: u64 = 4_000;
const PROBE_RESPONSE_TIMEOUT: Duration = Duration::from_secs(5);
const PROBE_URL: &str = "https%3A%2F%2Fspeed.cloudflare.com%2F__down%3Fbytes%3D1024";
#[cfg(test)]
const SECONDARY_PROBE_URL: &str = "https%3A%2F%2Fwww.gstatic.com%2Fgenerate_204";
const MAX_RESPONSE_BYTES: usize = 64 * 1024;

#[derive(Clone, Debug)]
pub(crate) struct SelectorControl {
    address: SocketAddr,
    secret: String,
    selector: String,
    outbounds: BTreeSet<String>,
    selected: String,
    failover: Vec<String>,
}

#[derive(Debug, PartialEq, Eq)]
pub(crate) enum SelectorSwitchError {
    Rejected(String),
    RolledBack(String),
    RollbackFailed(String),
}

impl SelectorSwitchError {
    pub(crate) fn rollback_failed(&self) -> bool {
        matches!(self, Self::RollbackFailed(_))
    }
}

impl fmt::Display for SelectorSwitchError {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Rejected(message) | Self::RolledBack(message) | Self::RollbackFailed(message) => {
                formatter.write_str(message)
            }
        }
    }
}

impl SelectorControl {
    pub(crate) fn active_slot(&self) -> usize {
        self.failover
            .iter()
            .position(|tag| tag == &self.selected)
            .unwrap_or(0)
    }

    #[cfg(test)]
    pub(crate) fn on_backup(&self) -> bool {
        self.active_slot() != 0
    }

    pub(crate) fn failover_order(&self) -> &[String] {
        &self.failover
    }

    // A working backup should only be interrupted to return to the primary.
    // During an outage, try every other eligible route in the user's order.
    pub(crate) fn candidates(&self, healthy: bool) -> Vec<String> {
        self.failover
            .iter()
            .take(if healthy { 1 } else { self.failover.len() })
            .filter(|tag| *tag != &self.selected)
            .cloned()
            .collect()
    }

    #[cfg(test)]
    pub(crate) fn alternate(&self) -> Option<&str> {
        self.failover
            .iter()
            .find(|tag| *tag != &self.selected)
            .map(String::as_str)
    }

    pub(crate) fn reset_to_default(&mut self) {
        if let Some(primary) = self.failover.first() {
            self.selected.clone_from(primary);
        }
    }

    pub(crate) fn disable_failover(&mut self) {
        self.failover.clear();
    }

    pub(crate) fn outbounds(&self) -> Vec<String> {
        self.outbounds.iter().cloned().collect()
    }

    pub(crate) fn wait_until_ready(&self, timeout: Duration) -> Result<(), String> {
        let deadline = std::time::Instant::now() + timeout;
        loop {
            if TcpStream::connect_timeout(&self.address, Duration::from_millis(200)).is_ok() {
                return Ok(());
            }
            if std::time::Instant::now() >= deadline {
                return Err("Служба проверки профилей не запустилась".to_string());
            }
            std::thread::sleep(Duration::from_millis(100));
        }
    }

    pub(crate) fn selected(&self) -> &str {
        &self.selected
    }

    pub(crate) fn supports(&self, outbound: &str) -> bool {
        self.outbounds.contains(outbound)
    }

    pub(crate) fn forget(&mut self, outbound: &str) -> Result<(), String> {
        if self.selected == outbound {
            return Err("SELECTOR_SELECTED_OUTBOUND".to_string());
        }
        if self.outbounds.len() <= 1 {
            return Err("SELECTOR_LAST_OUTBOUND".to_string());
        }
        if !self.outbounds.remove(outbound) {
            return Err("SELECTOR_UNKNOWN_OUTBOUND".to_string());
        }
        self.disable_failover();
        Ok(())
    }

    pub(crate) fn probe_outbound(&self, outbound: &str) -> Result<u64, String> {
        if !self.supports(outbound) && outbound != self.selector {
            return Err("SELECTOR_UNKNOWN_OUTBOUND".to_string());
        }
        verify_outbound(self, outbound, PROBE_URL)
    }

    #[cfg(test)]
    pub(crate) fn probe_alternate(&self) -> Result<u64, String> {
        let outbound = self.alternate().ok_or("VPN backup is unavailable")?;
        self.probe_outbound(outbound)
            .or_else(|_| verify_outbound(self, outbound, SECONDARY_PROBE_URL))
    }

    pub(crate) fn select(&mut self, outbound: &str) -> Result<(), String> {
        if !self.supports(outbound) {
            return Err("SELECTOR_UNKNOWN_OUTBOUND".to_string());
        }
        send_selection(self, outbound)?;
        self.selected = outbound.to_string();
        Ok(())
    }

    pub(crate) fn select_verified(&mut self, outbound: &str) -> Result<(), SelectorSwitchError> {
        if self.selected() == outbound {
            return Ok(());
        }
        if !self.supports(outbound) {
            return Err(SelectorSwitchError::Rejected(
                "SELECTOR_UNKNOWN_OUTBOUND".to_string(),
            ));
        }

        self.probe_outbound(outbound).map_err(|error| {
            SelectorSwitchError::Rejected(format!("Новый сервер не передает данные: {error}"))
        })?;

        self.select_and_validate(outbound, |control| {
            control.probe_outbound(&control.selector).map(|_| ())
        })
    }

    pub(crate) fn select_and_validate(
        &mut self,
        outbound: &str,
        validate: impl FnOnce(&Self) -> Result<(), String>,
    ) -> Result<(), SelectorSwitchError> {
        let previous = self.selected().to_string();
        self.select(outbound)
            .map_err(SelectorSwitchError::Rejected)?;
        if let Err(error) = validate(self) {
            let rollback = self.select(&previous);
            return Err(match rollback {
                Ok(()) => SelectorSwitchError::RolledBack(format!(
                    "Новый сервер не передает данные: {error}"
                )),
                Err(rollback_error) => SelectorSwitchError::RollbackFailed(format!(
                    "Новый сервер не передает данные, откат не удался: {error}; {rollback_error}"
                )),
            });
        }
        Ok(())
    }
}

pub(crate) fn update_selected_outbound(config: &str, outbound: &str) -> Result<String, String> {
    let mut config: Value = serde_json::from_str(config)
        .map_err(|error| format!("Некорректная конфигурация: {error}"))?;
    let selector = config
        .get_mut("outbounds")
        .and_then(Value::as_array_mut)
        .and_then(|outbounds| {
            outbounds.iter_mut().find(|candidate| {
                candidate.get("type").and_then(Value::as_str) == Some("selector")
                    && candidate.get("tag").and_then(Value::as_str) == Some(SELECTOR_TAG)
            })
        })
        .ok_or_else(|| "SELECTOR_NOT_AVAILABLE".to_string())?;
    let supported = selector
        .get("outbounds")
        .and_then(Value::as_array)
        .is_some_and(|outbounds| {
            outbounds
                .iter()
                .any(|value| value.as_str() == Some(outbound))
        });
    if !supported {
        return Err("SELECTOR_UNKNOWN_OUTBOUND".to_string());
    }
    selector
        .as_object_mut()
        .ok_or_else(|| "SELECTOR_NOT_AVAILABLE".to_string())?
        .insert("default".to_string(), Value::String(outbound.to_string()));
    Ok(config.to_string())
}

pub(crate) fn remove_outbound(config: &str, outbound: &str) -> Result<String, String> {
    let mut config: Value = serde_json::from_str(config)
        .map_err(|error| format!("Некорректная конфигурация: {error}"))?;
    let outbounds = config
        .get_mut("outbounds")
        .and_then(Value::as_array_mut)
        .ok_or_else(|| "SELECTOR_NOT_AVAILABLE".to_string())?;
    let selector_index = outbounds
        .iter()
        .position(|candidate| {
            candidate.get("type").and_then(Value::as_str) == Some("selector")
                && candidate.get("tag").and_then(Value::as_str) == Some(SELECTOR_TAG)
        })
        .ok_or_else(|| "SELECTOR_NOT_AVAILABLE".to_string())?;
    let matching_outbounds = outbounds
        .iter()
        .filter(|candidate| candidate.get("tag").and_then(Value::as_str) == Some(outbound))
        .count();
    if matching_outbounds != 1 {
        return Err("SELECTOR_UNKNOWN_OUTBOUND".to_string());
    }

    let selector = outbounds[selector_index]
        .as_object_mut()
        .ok_or_else(|| "SELECTOR_NOT_AVAILABLE".to_string())?;
    if selector.get("default").and_then(Value::as_str) == Some(outbound) {
        return Err("SELECTOR_SELECTED_OUTBOUND".to_string());
    }
    let selector_outbounds = selector
        .get_mut("outbounds")
        .and_then(Value::as_array_mut)
        .ok_or_else(|| "SELECTOR_NOT_AVAILABLE".to_string())?;
    if !selector_outbounds
        .iter()
        .any(|value| value.as_str() == Some(outbound))
    {
        return Err("SELECTOR_UNKNOWN_OUTBOUND".to_string());
    }
    if selector_outbounds.len() <= 1 {
        return Err("SELECTOR_LAST_OUTBOUND".to_string());
    }
    selector_outbounds.retain(|value| value.as_str() != Some(outbound));
    outbounds.retain(|candidate| candidate.get("tag").and_then(Value::as_str) != Some(outbound));
    Ok(config.to_string())
}

fn protocol_pair(config: &Value, tags: &BTreeSet<String>, primary: &str) -> Option<Vec<String>> {
    if tags.len() != 2 {
        return None;
    }
    let backup = tags.iter().find(|tag| tag.as_str() != primary)?;
    let outbounds = config["outbounds"].as_array()?;
    let first = outbounds.iter().find(|p| p["tag"] == primary)?;
    let second = outbounds.iter().find(|p| p["tag"] == backup.as_str())?;
    let host = first["server"].as_str()?;
    (first["type"] == "vless"
        && second["type"] == "hysteria2"
        && !host.is_empty()
        && host.eq_ignore_ascii_case(second["server"].as_str()?))
    .then(|| vec![primary.to_owned(), backup.clone()])
}

// Only the app's explicit, bounded queue enables cross-server recovery.
// Other selectors (e.g. subscription probes) can contain hundreds of entries.
fn explicit_failover(
    config: &Value,
    selector: &Value,
    selected: &str,
) -> Result<Vec<String>, String> {
    let invalid = "Некорректная очередь резервных профилей";
    let entries = selector["outbounds"].as_array().ok_or(invalid)?;
    if !(2..=10).contains(&entries.len()) || entries[0] != selected {
        return Err(invalid.into());
    }
    let mut order = Vec::new();
    for (index, tag) in entries.iter().enumerate() {
        let expected = format!("profile-{}", index + 1);
        let valid = ["outbounds", "endpoints"]
            .iter()
            .filter_map(|key| config[*key].as_array())
            .flatten()
            .any(|out| {
                out["tag"] == *tag
                    && (out["type"] == "wireguard"
                        || out["server"].as_str().is_some_and(|host| !host.is_empty())
                            && !matches!(
                                out["type"].as_str(),
                                Some("direct" | "block" | "selector" | "urltest")
                            ))
            });
        if tag != &expected || !valid {
            return Err(invalid.into());
        }
        order.push(expected);
    }
    Ok(order)
}

pub(crate) fn prepare_config(config: &str) -> Result<(String, Option<SelectorControl>), String> {
    let mut config: Value = serde_json::from_str(config)
        .map_err(|error| format!("Некорректная конфигурация: {error}"))?;
    let explicit = config
        .as_object_mut()
        .and_then(|root| root.remove("warpyFailover"))
        .is_some_and(|value| value == true);
    let Some(selector) = config
        .get("outbounds")
        .and_then(Value::as_array)
        .and_then(|outbounds| {
            outbounds.iter().find(|outbound| {
                outbound.get("type").and_then(Value::as_str) == Some("selector")
                    && outbound.get("tag").and_then(Value::as_str) == Some(SELECTOR_TAG)
            })
        })
    else {
        if explicit {
            return Err("Отсутствует группа резервных профилей".into());
        }
        return Ok((config.to_string(), None));
    };

    let outbounds = selector
        .get("outbounds")
        .and_then(Value::as_array)
        .map(|values| {
            values
                .iter()
                .filter_map(Value::as_str)
                .map(str::to_string)
                .collect::<BTreeSet<_>>()
        })
        .filter(|values| !values.is_empty())
        .ok_or_else(|| "Selector VPN не содержит серверов".to_string())?;
    let selected = selector
        .get("default")
        .and_then(Value::as_str)
        .filter(|selected| outbounds.contains(*selected))
        .or_else(|| outbounds.first().map(String::as_str))
        .ok_or_else(|| "Selector VPN не содержит активного сервера".to_string())?
        .to_string();
    let port = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))
        .and_then(|listener| listener.local_addr())
        .map_err(|error| format!("Не удалось подготовить управление VPN: {error}"))?
        .port();
    let address = SocketAddr::from((Ipv4Addr::LOCALHOST, port));
    let secret = random_secret()?;
    let failover = if explicit {
        explicit_failover(&config, selector, &selected)?
    } else {
        protocol_pair(&config, &outbounds, &selected).unwrap_or_default()
    };

    let root = config
        .as_object_mut()
        .ok_or_else(|| "Конфигурация VPN должна быть объектом".to_string())?;
    let experimental = root
        .entry("experimental")
        .or_insert_with(|| json!({}))
        .as_object_mut()
        .ok_or_else(|| "Некорректный раздел experimental".to_string())?;
    experimental.insert(
        "clash_api".to_string(),
        json!({
            "external_controller": address.to_string(),
            "secret": secret,
        }),
    );

    Ok((
        config.to_string(),
        Some(SelectorControl {
            failover,
            address,
            secret,
            selector: SELECTOR_TAG.to_string(),
            outbounds,
            selected,
        }),
    ))
}

fn send_selection(control: &SelectorControl, outbound: &str) -> Result<(), String> {
    let body =
        serde_json::to_string(&json!({ "name": outbound })).map_err(|error| error.to_string())?;
    let request = format!(
        "PUT /proxies/{} HTTP/1.1\r\nHost: {}\r\nAuthorization: Bearer {}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
        control.selector,
        control.address,
        control.secret,
        body.len(),
        body,
    );

    let response = send_request(control, &request, CONTROLLER_TIMEOUT)?;
    if !(200..300).contains(&response.status) {
        return Err(format!(
            "Не удалось переключить сервер (HTTP {})",
            response.status
        ));
    }
    Ok(())
}

fn verify_outbound(control: &SelectorControl, outbound: &str, url: &str) -> Result<u64, String> {
    let request = format!(
        "GET /proxies/{outbound}/delay?url={url}&timeout={PROBE_TIMEOUT_MS} HTTP/1.1\r\nHost: {}\r\nAuthorization: Bearer {}\r\nAccept: application/json\r\nConnection: close\r\n\r\n",
        control.address, control.secret,
    );
    let response = send_request(control, &request, PROBE_RESPONSE_TIMEOUT)?;
    if !(200..300).contains(&response.status) {
        return Err(format!("проверка сервера вернула HTTP {}", response.status));
    }
    let body: Value = serde_json::from_slice(&response.body)
        .map_err(|error| format!("проверка сервера вернула некорректный ответ: {error}"))?;
    let delay = body
        .get("delay")
        .and_then(Value::as_u64)
        .unwrap_or_default();
    if delay == 0 {
        return Err("проверка сервера не получила данные".to_string());
    }
    Ok(delay)
}

struct ControllerResponse {
    status: u16,
    body: Vec<u8>,
}

fn send_request(
    control: &SelectorControl,
    request: &str,
    timeout: Duration,
) -> Result<ControllerResponse, String> {
    let mut stream = TcpStream::connect_timeout(&control.address, CONTROLLER_TIMEOUT)
        .map_err(|error| format!("Управление VPN недоступно: {error}"))?;
    stream
        .set_read_timeout(Some(timeout))
        .and_then(|_| stream.set_write_timeout(Some(timeout)))
        .map_err(|error| format!("Не удалось настроить управление VPN: {error}"))?;
    stream
        .write_all(request.as_bytes())
        .map_err(|error| format!("Не удалось отправить команду VPN: {error}"))?;

    let mut response = Vec::with_capacity(1024);
    stream
        .take(MAX_RESPONSE_BYTES as u64)
        .read_to_end(&mut response)
        .map_err(|error| format!("Не удалось получить ответ VPN: {error}"))?;
    let headers_end = response
        .windows(4)
        .position(|window| window == b"\r\n\r\n")
        .ok_or_else(|| "Управление VPN вернуло некорректный ответ".to_string())?;
    let status_line = String::from_utf8_lossy(&response[..headers_end])
        .lines()
        .next()
        .unwrap_or_default()
        .to_string();
    let status = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|value| value.parse::<u16>().ok())
        .ok_or_else(|| "Управление VPN вернуло некорректный ответ".to_string())?;
    Ok(ControllerResponse {
        status,
        body: response[headers_end + 4..].to_vec(),
    })
}

pub(crate) fn random_secret() -> Result<String, String> {
    let mut bytes = [0_u8; 32];
    let status = unsafe {
        BCryptGenRandom(
            ptr::null_mut(),
            bytes.as_mut_ptr(),
            bytes.len() as u32,
            BCRYPT_USE_SYSTEM_PREFERRED_RNG,
        )
    };
    if status < 0 {
        return Err(format!(
            "Не удалось защитить управление VPN (0x{:08X})",
            status as u32
        ));
    }
    Ok(bytes.iter().map(|byte| format!("{byte:02x}")).collect())
}

#[cfg(test)]
mod tests {
    use super::{
        prepare_config, remove_outbound, update_selected_outbound, SelectorControl,
        SelectorSwitchError,
    };
    use std::{
        collections::BTreeSet,
        io::{Read, Write},
        net::TcpListener,
        thread,
    };

    fn multi_server_config(count: usize) -> serde_json::Value {
        let tags: Vec<_> = (1..=count).map(|i| format!("profile-{i}")).collect();
        let mut outbounds = vec![serde_json::json!({
            "type":"selector","tag":"proxy","outbounds":tags,"default":"profile-1"
        })];
        for tag in tags {
            outbounds.push(serde_json::json!({
                "type":"vless","tag":tag,"server":format!("{tag}.example")
            }));
        }
        serde_json::json!({"outbounds":outbounds,"warpyFailover":true})
    }

    #[test]
    fn cross_server_failover_requires_explicit_consent_and_strips_runtime_marker() {
        let mut config = multi_server_config(3);
        config.as_object_mut().unwrap().remove("warpyFailover");
        let (_, plain) = prepare_config(&config.to_string()).unwrap();
        assert!(plain.unwrap().alternate().is_none());
        config["warpyFailover"] = true.into();
        let (prepared, control) = prepare_config(&config.to_string()).unwrap();
        assert!(!prepared.contains("warpyFailover"));
        assert_eq!(control.unwrap().alternate(), Some("profile-2"));
    }

    #[test]
    fn failover_rejects_duplicate_outbounds_direct_routes_and_oversized_queues() {
        let mut invalid = multi_server_config(3);
        invalid["outbounds"][0]["outbounds"][2] = "profile-1".into();
        assert!(prepare_config(&invalid.to_string()).is_err());
        let mut invalid = multi_server_config(3);
        invalid["outbounds"][2]["type"] = "direct".into();
        assert!(prepare_config(&invalid.to_string()).is_err());
        assert!(prepare_config(&multi_server_config(11).to_string()).is_err());
    }

    #[test]
    fn multi_server_probes_preserve_numeric_order_and_stop_after_manual_override() {
        let config = multi_server_config(10);
        let mut control = prepare_config(&config.to_string()).unwrap().1.unwrap();
        assert!(control.candidates(true).is_empty());
        assert_eq!(
            control.candidates(false),
            (2..=10).map(|i| format!("profile-{i}")).collect::<Vec<_>>()
        );
        control.selected = "profile-9".into();
        assert_eq!(control.candidates(true), ["profile-1"]);
        assert_eq!(control.active_slot(), 8);
        control.reset_to_default();
        assert_eq!(control.selected(), "profile-1");
        control.disable_failover();
        assert!(control.candidates(false).is_empty());
    }

    #[test]
    fn injects_private_controller_for_proxy_selector() {
        let config = r#"{
          "outbounds": [
            {"type":"selector","tag":"proxy","outbounds":["profile-1","profile-2"],"default":"profile-2"},
            {"type":"direct","tag":"profile-1"},
            {"type":"direct","tag":"profile-2"}
          ]
        }"#;
        let (prepared, control) = prepare_config(config).expect("prepare selector config");
        let prepared: serde_json::Value = serde_json::from_str(&prepared).unwrap();
        let endpoint = prepared
            .pointer("/experimental/clash_api/external_controller")
            .and_then(serde_json::Value::as_str)
            .unwrap();
        let secret = prepared
            .pointer("/experimental/clash_api/secret")
            .and_then(serde_json::Value::as_str)
            .unwrap();

        assert!(endpoint.starts_with("127.0.0.1:"));
        assert_eq!(secret.len(), 64);
        let control = control.expect("selector control");
        assert_eq!(control.selected(), "profile-2");
        assert!(control.supports("profile-1"));
        assert!(!control.supports("profile-3"));
    }

    #[test]
    fn leaves_single_profile_config_without_controller() {
        let config = r#"{"outbounds":[{"type":"direct","tag":"proxy"}]}"#;
        let (prepared, control) = prepare_config(config).expect("prepare config");
        let prepared: serde_json::Value = serde_json::from_str(&prepared).unwrap();

        assert!(prepared.get("experimental").is_none());
        assert!(control.is_none());
    }

    #[test]
    fn sends_authenticated_selector_request_and_updates_state() {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind test controller");
        let address = listener.local_addr().unwrap();
        let server = thread::spawn(move || {
            let (mut stream, _) = listener.accept().expect("accept selector request");
            let mut request = [0_u8; 2048];
            let count = stream.read(&mut request).expect("read selector request");
            let request = String::from_utf8_lossy(&request[..count]);
            assert!(request.starts_with("PUT /proxies/proxy HTTP/1.1\r\n"));
            assert!(request.contains("Authorization: Bearer private-secret\r\n"));
            assert!(request.ends_with(r#"{"name":"profile-2"}"#));
            stream
                .write_all(
                    b"HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                )
                .expect("write selector response");
        });
        let mut control = SelectorControl {
            failover: Vec::new(),
            address,
            secret: "private-secret".to_string(),
            selector: "proxy".to_string(),
            outbounds: BTreeSet::from(["profile-1".to_string(), "profile-2".to_string()]),
            selected: "profile-1".to_string(),
        };

        control.select("profile-2").expect("select outbound");
        server.join().expect("join test controller");
        assert_eq!(control.selected(), "profile-2");
    }

    #[test]
    fn rejects_unknown_outbound_without_contacting_controller() {
        let mut control = SelectorControl {
            failover: Vec::new(),
            address: "127.0.0.1:9".parse().unwrap(),
            secret: "private-secret".to_string(),
            selector: "proxy".to_string(),
            outbounds: BTreeSet::from(["profile-1".to_string()]),
            selected: "profile-1".to_string(),
        };

        assert_eq!(
            control.select("profile-2").unwrap_err(),
            "SELECTOR_UNKNOWN_OUTBOUND"
        );
        assert_eq!(control.selected(), "profile-1");
    }

    #[test]
    fn unreachable_outbound_is_rejected_before_selection() {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind test controller");
        let address = listener.local_addr().unwrap();
        let server = thread::spawn(move || {
            let (mut stream, _) = listener.accept().expect("accept delay request");
            let mut request = [0_u8; 2048];
            let count = stream.read(&mut request).expect("read delay request");
            let request = String::from_utf8_lossy(&request[..count]);
            assert!(request.starts_with("GET /proxies/profile-2/delay?"));
            let body = r#"{"message":"timeout"}"#;
            let response = format!(
                "HTTP/1.1 504 Gateway Timeout\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                body.len()
            );
            stream
                .write_all(response.as_bytes())
                .expect("write delay response");
        });
        let mut control = SelectorControl {
            failover: Vec::new(),
            address,
            secret: "private-secret".to_string(),
            selector: "proxy".to_string(),
            outbounds: BTreeSet::from(["profile-1".to_string(), "profile-2".to_string()]),
            selected: "profile-1".to_string(),
        };

        let error = control.select_verified("profile-2").unwrap_err();
        server.join().expect("join test controller");
        assert!(matches!(error, SelectorSwitchError::Rejected(_)));
        assert!(error
            .to_string()
            .contains("Новый сервер не передает данные"));
        assert_eq!(control.selected(), "profile-1");
    }

    #[test]
    fn failed_post_selection_verification_rolls_selector_back() {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind test controller");
        let address = listener.local_addr().unwrap();
        let server = thread::spawn(move || {
            let responses = [
                ("GET /proxies/profile-2/delay?", 200, r#"{"delay":42}"#),
                ("PUT /proxies/proxy HTTP/1.1", 204, ""),
                ("GET /proxies/proxy/delay?", 503, r#"{"message":"failed"}"#),
                ("PUT /proxies/proxy HTTP/1.1", 204, ""),
            ];
            for (expected, status, body) in responses {
                let (mut stream, _) = listener.accept().expect("accept selector request");
                let mut request = [0_u8; 2048];
                let count = stream.read(&mut request).expect("read selector request");
                let request = String::from_utf8_lossy(&request[..count]);
                assert!(
                    request.starts_with(expected),
                    "unexpected request: {request}"
                );
                let reason = if status == 204 { "No Content" } else { "OK" };
                let response = format!(
                    "HTTP/1.1 {status} {reason}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                stream
                    .write_all(response.as_bytes())
                    .expect("write selector response");
            }
        });
        let mut control = SelectorControl {
            failover: Vec::new(),
            address,
            secret: "private-secret".to_string(),
            selector: "proxy".to_string(),
            outbounds: BTreeSet::from(["profile-1".to_string(), "profile-2".to_string()]),
            selected: "profile-1".to_string(),
        };

        let error = control.select_verified("profile-2").unwrap_err();
        server.join().expect("join test controller");
        assert!(matches!(error, SelectorSwitchError::RolledBack(_)));
        assert!(error
            .to_string()
            .contains("Новый сервер не передает данные"));
        assert_eq!(control.selected(), "profile-1");
    }

    #[test]
    fn reports_failed_post_selection_rollback_separately() {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind test controller");
        let address = listener.local_addr().unwrap();
        let server = thread::spawn(move || {
            let responses = [
                ("GET /proxies/profile-2/delay?", 200, r#"{"delay":42}"#),
                ("PUT /proxies/proxy HTTP/1.1", 204, ""),
                ("GET /proxies/proxy/delay?", 503, r#"{"message":"failed"}"#),
                (
                    "PUT /proxies/proxy HTTP/1.1",
                    500,
                    r#"{"message":"failed"}"#,
                ),
            ];
            for (expected, status, body) in responses {
                let (mut stream, _) = listener.accept().expect("accept selector request");
                let mut request = [0_u8; 2048];
                let count = stream.read(&mut request).expect("read selector request");
                let request = String::from_utf8_lossy(&request[..count]);
                assert!(
                    request.starts_with(expected),
                    "unexpected request: {request}"
                );
                let response = format!(
                    "HTTP/1.1 {status} Test\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                stream
                    .write_all(response.as_bytes())
                    .expect("write selector response");
            }
        });
        let mut control = SelectorControl {
            failover: Vec::new(),
            address,
            secret: "private-secret".to_string(),
            selector: "proxy".to_string(),
            outbounds: BTreeSet::from(["profile-1".to_string(), "profile-2".to_string()]),
            selected: "profile-1".to_string(),
        };

        let error = control.select_verified("profile-2").unwrap_err();
        server.join().expect("join test controller");
        assert!(matches!(error, SelectorSwitchError::RollbackFailed(_)));
        assert!(error.rollback_failed());
        assert_eq!(control.selected(), "profile-2");
    }

    #[test]
    fn updates_selector_default_for_recovery() {
        let config = r#"{
          "outbounds": [
            {"type":"selector","tag":"proxy","outbounds":["profile-1","profile-2"],"default":"profile-1"},
            {"type":"direct","tag":"profile-1"},
            {"type":"direct","tag":"profile-2"}
          ]
        }"#;

        let updated = update_selected_outbound(config, "profile-2").expect("update selector");
        let updated: serde_json::Value = serde_json::from_str(&updated).unwrap();
        assert_eq!(
            updated
                .pointer("/outbounds/0/default")
                .and_then(serde_json::Value::as_str),
            Some("profile-2")
        );
    }

    #[test]
    fn rejects_unknown_recovery_outbound() {
        let config = r#"{
          "outbounds": [
            {"type":"selector","tag":"proxy","outbounds":["profile-1"],"default":"profile-1"},
            {"type":"direct","tag":"profile-1"}
          ]
        }"#;

        assert_eq!(
            update_selected_outbound(config, "profile-2").unwrap_err(),
            "SELECTOR_UNKNOWN_OUTBOUND"
        );
    }

    #[test]
    fn removes_inactive_outbound_from_selector_and_recovery_config() {
        let config = r#"{
          "outbounds": [
            {"type":"selector","tag":"proxy","outbounds":["profile-1","profile-2"],"default":"profile-1"},
            {"type":"direct","tag":"profile-1"},
            {"type":"direct","tag":"profile-2"}
          ]
        }"#;

        let updated = remove_outbound(config, "profile-2").expect("remove inactive outbound");
        let updated: serde_json::Value = serde_json::from_str(&updated).unwrap();
        assert_eq!(
            updated.pointer("/outbounds/0/outbounds"),
            Some(&serde_json::json!(["profile-1"]))
        );
        assert!(
            updated
                .get("outbounds")
                .and_then(serde_json::Value::as_array)
                .unwrap()
                .iter()
                .all(|value| value.get("tag").and_then(serde_json::Value::as_str)
                    != Some("profile-2"))
        );
    }

    #[test]
    fn rejects_removing_selected_outbound() {
        let config = r#"{
          "outbounds": [
            {"type":"selector","tag":"proxy","outbounds":["profile-1","profile-2"],"default":"profile-1"},
            {"type":"direct","tag":"profile-1"},
            {"type":"direct","tag":"profile-2"}
          ]
        }"#;

        assert_eq!(
            remove_outbound(config, "profile-1").unwrap_err(),
            "SELECTOR_SELECTED_OUTBOUND"
        );
    }

    #[test]
    fn runtime_control_rejects_forgetting_selected_outbound() {
        let mut control = SelectorControl {
            failover: Vec::new(),
            address: "127.0.0.1:9".parse().unwrap(),
            secret: "private-secret".to_string(),
            selector: "proxy".to_string(),
            outbounds: BTreeSet::from(["profile-1".to_string(), "profile-2".to_string()]),
            selected: "profile-1".to_string(),
        };

        assert_eq!(
            control.forget("profile-1").unwrap_err(),
            "SELECTOR_SELECTED_OUTBOUND"
        );
        assert!(control.supports("profile-1"));
    }
}
