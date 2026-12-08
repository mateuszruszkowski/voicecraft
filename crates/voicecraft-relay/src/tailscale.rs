//! Tailscale `whois` peer verification for zero-token auth inside the tailnet.

use std::collections::{HashMap, HashSet};
use std::net::IpAddr;
use std::path::PathBuf;
use std::process::Stdio;
use std::sync::RwLock;
use std::time::{Duration, Instant};

use clap::ValueEnum;
use serde::Serialize;
use serde_json::Value;
use tokio::process::Command;
use tokio::time::timeout;
use tracing::{debug, warn};

const CLI_TIMEOUT: Duration = Duration::from_secs(3);
const POSITIVE_TTL: Duration = Duration::from_secs(60);
const NEGATIVE_TTL: Duration = Duration::from_secs(5);
const PEERS_TTL: Duration = Duration::from_secs(15);

#[derive(ValueEnum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum TailscaleAuthMode {
    /// Enable Tailscale peer verification when bound to a Tailscale IP.
    Auto,
    /// Always enable Tailscale peer verification.
    On,
    /// Disable Tailscale peer verification (require bearer token unless dry-run).
    Off,
}

impl TailscaleAuthMode {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Auto => "auto",
            Self::On => "on",
            Self::Off => "off",
        }
    }

    pub fn is_enabled(self, bind_ip: IpAddr) -> bool {
        match self {
            Self::Auto => is_tailscale_ip(bind_ip),
            Self::On => true,
            Self::Off => false,
        }
    }
}

/// Returns true for Tailscale CGNAT IPv4 (`100.64.0.0/10`) and IPv6 (`fd7a:115c:a1e0::/48`).
pub fn is_tailscale_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            let o = v4.octets();
            o[0] == 100 && (o[1] & 0xC0) == 64
        }
        IpAddr::V6(v6) => {
            let s = v6.segments();
            s[0] == 0xfd7a && s[1] == 0x115c && s[2] == 0xa1e0
        }
    }
}

pub fn resolve_tailscale_bin(configured: Option<PathBuf>) -> PathBuf {
    if let Some(p) = configured {
        if p.as_os_str() != "tailscale" && !p.as_os_str().is_empty() {
            return p;
        }
    }
    if let Some(path_var) = std::env::var_os("PATH") {
        for dir in std::env::split_paths(&path_var) {
            let candidate = dir.join("tailscale");
            if candidate.is_file() {
                return candidate;
            }
        }
    }
    for candidate in [
        "/opt/homebrew/bin/tailscale",
        "/usr/bin/tailscale",
        "/usr/local/bin/tailscale",
        "/Applications/Tailscale.app/Contents/MacOS/Tailscale",
    ] {
        let p = PathBuf::from(candidate);
        if p.is_file() {
            return p;
        }
    }
    PathBuf::from("tailscale")
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct TailscaleSelf {
    pub user_id: Option<u64>,
    pub magic_dns_suffix: Option<String>,
    pub node_name: Option<String>,
}

/// Parses `tailscale status --json` for the local node's user ID, MagicDNS suffix, and short name.
pub fn parse_status_self(json: &str) -> Option<TailscaleSelf> {
    let v: Value = serde_json::from_str(json).ok()?;
    let self_obj = v.get("Self")?;
    let user_id = self_obj.get("UserID").and_then(|u| u.as_u64());
    let magic_dns_suffix = v
        .get("MagicDNSSuffix")
        .and_then(|s| s.as_str())
        .map(|s| s.trim_matches('.').to_string())
        .filter(|s| !s.is_empty());
    let node_name = self_obj
        .get("DNSName")
        .and_then(|s| s.as_str())
        .map(|s| s.trim_matches('.'))
        .and_then(|s| s.split('.').next())
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .or_else(|| {
            self_obj
                .get("HostName")
                .and_then(|s| s.as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string)
        });

    Some(TailscaleSelf {
        user_id,
        magic_dns_suffix,
        node_name,
    })
}

/// Verifies `tailscale whois --json` output against our own tailnet suffix and user ID.
pub fn parse_whois_peer(json: &str, self_info: &TailscaleSelf) -> Option<String> {
    let v: Value = serde_json::from_str(json).ok()?;
    let node = v.get("Node")?;
    let node_name = node
        .get("Name")
        .and_then(|n| n.as_str())?
        .trim_end_matches('.');
    if node_name.is_empty() {
        return None;
    }

    if let Some(suffix) = self_info
        .magic_dns_suffix
        .as_deref()
        .filter(|s| !s.is_empty())
    {
        let required = format!(".{}", suffix.to_ascii_lowercase());
        if !node_name.to_ascii_lowercase().ends_with(&required) {
            return None;
        }
    }

    let is_tagged = node
        .get("Tags")
        .and_then(|t| t.as_array())
        .map(|t| !t.is_empty())
        .unwrap_or(false);
    let peer_user_id = node.get("User").and_then(|u| u.as_u64());

    // Fail closed: without our own user ID an untagged peer cannot be matched.
    if !is_tagged && (self_info.user_id.is_none() || peer_user_id != self_info.user_id) {
        return None;
    }

    Some(node_name.split('.').next().unwrap_or(node_name).to_string())
}

#[derive(Clone, Debug, Serialize, PartialEq, Eq)]
pub struct TailscalePeerInfo {
    pub name: String,
    pub fqdn: String,
    pub ip: String,
    pub online: bool,
}

fn extract_peer(obj: &Value, default_online: bool) -> Option<TailscalePeerInfo> {
    let ip = obj
        .get("TailscaleIPs")?
        .as_array()?
        .iter()
        .filter_map(|v| v.as_str())
        .find(|s| s.parse::<std::net::Ipv4Addr>().is_ok())?
        .to_string();

    let dns_name = obj
        .get("DNSName")
        .and_then(|v| v.as_str())
        .map(|s| s.trim_matches('.'))
        .filter(|s| !s.is_empty());
    let host_name = obj
        .get("HostName")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty());

    let fqdn = dns_name.or(host_name).unwrap_or(ip.as_str()).to_string();
    let name = dns_name
        .and_then(|d| d.split('.').next())
        .filter(|s| !s.is_empty())
        .or(host_name)
        .unwrap_or(ip.as_str())
        .to_string();
    let online = obj
        .get("Online")
        .and_then(|v| v.as_bool())
        .unwrap_or(default_online);

    Some(TailscalePeerInfo {
        name,
        fqdn,
        ip,
        online,
    })
}

/// Parses `tailscale status --json` into deduplicated IPv4 peers (`Self` + `Peer`).
pub fn parse_status_peers(json: &str) -> Vec<TailscalePeerInfo> {
    let Ok(v) = serde_json::from_str::<Value>(json) else {
        return Vec::new();
    };
    let mut seen = HashSet::new();
    let mut peers = Vec::new();

    if let Some(self_obj) = v.get("Self") {
        if let Some(peer) = extract_peer(self_obj, true) {
            if seen.insert(peer.ip.clone()) {
                peers.push(peer);
            }
        }
    }
    if let Some(map) = v.get("Peer").and_then(|p| p.as_object()) {
        for obj in map.values() {
            if let Some(peer) = extract_peer(obj, false) {
                if seen.insert(peer.ip.clone()) {
                    peers.push(peer);
                }
            }
        }
    }

    peers.sort_by(|a, b| {
        (!a.online, a.name.to_ascii_lowercase(), &a.ip).cmp(&(
            !b.online,
            b.name.to_ascii_lowercase(),
            &b.ip,
        ))
    });
    peers
}

struct CacheEntry {
    expires_at: Instant,
    peer_name: Option<String>,
}

pub struct TailscaleVerifier {
    bin: PathBuf,
    self_info: RwLock<Option<TailscaleSelf>>,
    cache: RwLock<HashMap<IpAddr, CacheEntry>>,
    peers_cache: RwLock<Option<(Instant, Vec<TailscalePeerInfo>)>>,
}

impl TailscaleVerifier {
    pub fn new(bin: PathBuf) -> Self {
        Self {
            bin,
            self_info: RwLock::new(None),
            cache: RwLock::new(HashMap::new()),
            peers_cache: RwLock::new(None),
        }
    }

    pub async fn self_node_name(&self) -> Option<String> {
        self.ensure_self_info().await?.node_name
    }

    pub async fn list_peers(&self) -> Vec<TailscalePeerInfo> {
        let now = Instant::now();
        if let Ok(guard) = self.peers_cache.read() {
            if let Some((expires_at, peers)) = guard.as_ref() {
                if now < *expires_at {
                    return peers.clone();
                }
            }
        }

        let Some(stdout) = self.run_cli(&["status", "--json"]).await else {
            return Vec::new();
        };
        let peers = parse_status_peers(&stdout);
        if !peers.is_empty() {
            if let Ok(mut guard) = self.peers_cache.write() {
                *guard = Some((now + PEERS_TTL, peers.clone()));
            }
        }
        peers
    }

    /// Returns short peer name if `ip` belongs to the same tailnet (and user, if untagged).
    pub async fn verify_peer(&self, ip: IpAddr) -> Option<String> {
        if !is_tailscale_ip(ip) {
            return None;
        }

        let now = Instant::now();
        if let Ok(guard) = self.cache.read() {
            if let Some(entry) = guard.get(&ip) {
                if now < entry.expires_at {
                    return entry.peer_name.clone();
                }
            }
        }

        let self_info = self.ensure_self_info().await?;

        let peer_name = match self.run_cli(&["whois", "--json", &ip.to_string()]).await {
            Some(stdout) => parse_whois_peer(&stdout, &self_info),
            None => None,
        };

        let ttl = if peer_name.is_some() {
            POSITIVE_TTL
        } else {
            NEGATIVE_TTL
        };
        if let Ok(mut guard) = self.cache.write() {
            if guard.len() > 256 {
                guard.retain(|_, v| v.expires_at > now);
            }
            guard.insert(
                ip,
                CacheEntry {
                    expires_at: now + ttl,
                    peer_name: peer_name.clone(),
                },
            );
        }

        peer_name
    }

    async fn ensure_self_info(&self) -> Option<TailscaleSelf> {
        if let Ok(guard) = self.self_info.read() {
            if let Some(info) = guard.as_ref() {
                return Some(info.clone());
            }
        }

        let stdout = self.run_cli(&["status", "--json"]).await?;
        let parsed = parse_status_self(&stdout)?;
        if parsed.user_id.is_none() && parsed.magic_dns_suffix.is_none() {
            warn!("tailscale status --json lacked both UserID and MagicDNSSuffix; failing closed");
            return None;
        }
        debug!(
            node = ?parsed.node_name,
            suffix = ?parsed.magic_dns_suffix,
            "loaded local tailscale identity"
        );
        if let Ok(mut guard) = self.self_info.write() {
            *guard = Some(parsed.clone());
        }
        Some(parsed)
    }

    async fn run_cli(&self, args: &[&str]) -> Option<String> {
        let mut cmd = Command::new(&self.bin);
        cmd.args(args)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .kill_on_drop(true);

        let output = match timeout(CLI_TIMEOUT, cmd.output()).await {
            Ok(Ok(out)) => out,
            Ok(Err(err)) => {
                warn!(bin = %self.bin.display(), ?args, error = %err, "failed to run tailscale");
                return None;
            }
            Err(_) => {
                warn!(bin = %self.bin.display(), ?args, "tailscale command timed out");
                return None;
            }
        };

        if !output.status.success() {
            let stderr = String::from_utf8_lossy(&output.stderr);
            warn!(?args, status = %output.status, stderr = %stderr.trim(), "tailscale exited non-zero");
            return None;
        }

        Some(String::from_utf8_lossy(&output.stdout).into_owned())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{Ipv4Addr, Ipv6Addr};

    #[test]
    fn tailscale_ip_ranges() {
        assert!(is_tailscale_ip(IpAddr::V4(Ipv4Addr::new(100, 64, 0, 1))));
        assert!(is_tailscale_ip(IpAddr::V4(Ipv4Addr::new(
            100, 110, 110, 20
        ))));
        assert!(is_tailscale_ip(IpAddr::V4(Ipv4Addr::new(
            100, 127, 255, 254
        ))));
        assert!(!is_tailscale_ip(IpAddr::V4(Ipv4Addr::new(100, 63, 255, 1))));
        assert!(!is_tailscale_ip(IpAddr::V4(Ipv4Addr::new(100, 128, 0, 1))));
        assert!(!is_tailscale_ip(IpAddr::V4(Ipv4Addr::new(127, 0, 0, 1))));
        assert!(!is_tailscale_ip(IpAddr::V4(Ipv4Addr::new(192, 168, 1, 10))));

        assert!(is_tailscale_ip(IpAddr::V6(Ipv6Addr::new(
            0xfd7a, 0x115c, 0xa1e0, 0, 0, 0, 0, 1
        ))));
        assert!(!is_tailscale_ip(IpAddr::V6(Ipv6Addr::LOCALHOST)));
    }

    #[test]
    fn auth_mode_activation() {
        let ts_ip = IpAddr::V4(Ipv4Addr::new(100, 110, 110, 100));
        let lo_ip = IpAddr::V4(Ipv4Addr::LOCALHOST);

        assert!(TailscaleAuthMode::Auto.is_enabled(ts_ip));
        assert!(!TailscaleAuthMode::Auto.is_enabled(lo_ip));
        assert!(TailscaleAuthMode::On.is_enabled(lo_ip));
        assert!(!TailscaleAuthMode::Off.is_enabled(ts_ip));
    }

    #[test]
    fn parses_status_self_json() {
        let raw = r#"{
            "MagicDNSSuffix": "example-tailnet.ts.net",
            "Self": {
                "HostName": "studio",
                "DNSName": "studio.example-tailnet.ts.net.",
                "UserID": 1111111111111111
            }
        }"#;
        let parsed = parse_status_self(raw).expect("status should parse");
        assert_eq!(parsed.user_id, Some(1111111111111111));
        assert_eq!(
            parsed.magic_dns_suffix.as_deref(),
            Some("example-tailnet.ts.net")
        );
        assert_eq!(parsed.node_name.as_deref(), Some("studio"));
    }

    #[test]
    fn whois_allows_same_tailnet_same_user_and_tagged_and_rejects_foreign() {
        let self_info = TailscaleSelf {
            user_id: Some(1111111111111111),
            magic_dns_suffix: Some("example-tailnet.ts.net".into()),
            node_name: Some("studio".into()),
        };

        let same_user =
            r#"{"Node":{"Name":"x200.example-tailnet.ts.net.","User":1111111111111111}}"#;
        assert_eq!(
            parse_whois_peer(same_user, &self_info).as_deref(),
            Some("x200")
        );

        let tagged_same_tailnet = r#"{
            "Node":{
                "Name":"relay-box.example-tailnet.ts.net.",
                "User":999999,
                "Tags":["tag:server"]
            }
        }"#;
        assert_eq!(
            parse_whois_peer(tagged_same_tailnet, &self_info).as_deref(),
            Some("relay-box")
        );

        let foreign_tailnet =
            r#"{"Node":{"Name":"guest.other-tailnet.ts.net.","User":1111111111111111}}"#;
        assert_eq!(parse_whois_peer(foreign_tailnet, &self_info), None);

        let different_user =
            r#"{"Node":{"Name":"friend.example-tailnet.ts.net.","User":123456789}}"#;
        assert_eq!(parse_whois_peer(different_user, &self_info), None);

        let unknown_self = TailscaleSelf {
            user_id: None,
            ..self_info.clone()
        };
        assert_eq!(parse_whois_peer(same_user, &unknown_self), None);

        assert_eq!(parse_whois_peer("not-json", &self_info), None);
        assert_eq!(
            parse_whois_peer(r#"{"Node":{"Name":""}}"#, &self_info),
            None
        );
    }

    #[test]
    fn parses_status_peers_json() {
        let raw = r#"{
            "Self": {
                "HostName": "studio",
                "DNSName": "studio.example-tailnet.ts.net.",
                "TailscaleIPs": ["100.110.110.100", "fd7a:115c:a1e0::1"]
            },
            "Peer": {
                "nodekey:1": {
                    "HostName": "V2454A",
                    "DNSName": "x200.example-tailnet.ts.net.",
                    "TailscaleIPs": ["100.110.110.20"],
                    "Online": true
                },
                "nodekey:2": {
                    "HostName": "rogo",
                    "DNSName": "rogo.example-tailnet.ts.net.",
                    "TailscaleIPs": ["100.110.110.5"],
                    "Online": true
                },
                "nodekey:3": {
                    "HostName": "Tablet",
                    "DNSName": "tablet.example-tailnet.ts.net.",
                    "TailscaleIPs": ["100.109.231.118"],
                    "Online": false
                },
                "nodekey:4": {
                    "HostName": "ipv6-only",
                    "DNSName": "v6.example-tailnet.ts.net.",
                    "TailscaleIPs": ["fd7a:115c:a1e0::2"],
                    "Online": true
                }
            }
        }"#;
        let peers = parse_status_peers(raw);
        assert_eq!(peers.len(), 4);
        assert_eq!(peers[0].name, "rogo");
        assert!(peers[0].online);
        assert_eq!(peers[1].name, "studio");
        assert!(peers[1].online);
        assert_eq!(peers[2].name, "x200");
        assert!(peers[2].online);
        assert_eq!(peers[3].name, "tablet");
        assert!(!peers[3].online);
        assert_eq!(peers[3].ip, "100.109.231.118");
    }
}
