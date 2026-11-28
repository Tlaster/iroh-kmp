use std::{
    collections::BTreeSet,
    net::SocketAddr,
    sync::{Arc, Mutex, Weak},
};

use iroh::{
    Endpoint, EndpointAddr, EndpointId, RelayMode, RelayUrl, SecretKey,
    endpoint::{Connection, presets},
};
use n0_future::StreamExt;
use tokio::sync::RwLock;
use tokio_util::sync::CancellationToken;

#[cfg(target_os = "android")]
mod android;
mod stream;
use stream::NativeStream;

// Kotlin/Native distributes this static library inside its cinterop KLIB.
#[cfg(not(target_os = "android"))]
#[used]
static THIRD_PARTY_NOTICES: &[u8] =
    include_bytes!("../../notices/iroh-kmp/THIRD-PARTY-NOTICES.txt");

uniffi::setup_scaffolding!();

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum BridgeError {
    #[error("{detail}")]
    InvalidInput { detail: String },
    #[error("Endpoint or stream closed")]
    Closed,
    #[error("{detail}")]
    Transport { detail: String },
}

fn invalid(detail: &str) -> BridgeError {
    BridgeError::InvalidInput {
        detail: detail.into(),
    }
}

fn transport(error: impl std::fmt::Display) -> BridgeError {
    BridgeError::Transport {
        detail: error.to_string(),
    }
}

fn relay_url(text: &str) -> Result<RelayUrl, BridgeError> {
    let url: RelayUrl = text.parse().map_err(|_| invalid("Invalid relay URL"))?;
    if !matches!(url.scheme(), "http" | "https")
        || url.host().is_none()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
    {
        return Err(invalid(
            "Expected an HTTP(S) relay URL without credentials, query or fragment",
        ));
    }
    Ok(url)
}

#[derive(uniffi::Record)]
pub struct NativeAddress {
    pub id: String,
    pub ip_addresses: Vec<String>,
    pub relay_urls: Vec<String>,
}

impl NativeAddress {
    fn into_addr(self, allowed: &BTreeSet<RelayUrl>) -> Result<EndpointAddr, BridgeError> {
        let id: EndpointId = self
            .id
            .parse()
            .map_err(|_| invalid("Invalid endpoint ID"))?;
        let mut addr = EndpointAddr::new(id);
        for candidate in self.relay_urls {
            let url = relay_url(&candidate)?;
            if !allowed.contains(&url) {
                return Err(invalid("Peer relay is not configured on this endpoint"));
            }
            addr = addr.with_relay_url(url);
        }
        for candidate in self.ip_addresses {
            let ip: SocketAddr = candidate
                .parse()
                .map_err(|_| invalid("Invalid numeric socket address"))?;
            if ip.port() == 0 || ip.ip().is_unspecified() || ip.ip().is_multicast() {
                return Err(invalid("Invalid peer socket address"));
            }
            addr = addr.with_ip_addr(ip);
        }
        if addr.addrs.is_empty() {
            return Err(invalid("Peer address requires an IP or relay candidate"));
        }
        Ok(addr)
    }
}

// Connection and stream handles each retain a noq UDP sender. Track them weakly so
// shutdown can release the socket even if the foreign caller keeps closed wrappers.
struct Handles<T>(Mutex<Vec<Weak<T>>>);

impl<T> Default for Handles<T> {
    fn default() -> Self {
        Self(Mutex::new(Vec::new()))
    }
}

impl<T> Handles<T> {
    fn track(&self, handle: Arc<T>) -> Arc<T> {
        let mut handles = self.0.lock().unwrap();
        // Trim expired entries before growing the registry.
        if handles.len() == handles.capacity() {
            handles.retain(|h| h.strong_count() > 0);
        }
        handles.push(Arc::downgrade(&handle));
        handle
    }

    fn take(&self) -> impl Iterator<Item = Arc<T>> + use<T> {
        std::mem::take(&mut *self.0.lock().unwrap())
            .into_iter()
            .filter_map(|h| h.upgrade())
    }
}

#[derive(Default)]
struct Children {
    connections: Handles<NativeConnection>,
    streams: Handles<NativeStream>,
}

#[derive(uniffi::Object)]
pub struct NativeEndpoint {
    inner: RwLock<Option<Endpoint>>,
    closing: CancellationToken,
    id: EndpointId,
    children: Arc<Children>,
    alpn: Vec<u8>,
    allowed_relays: BTreeSet<RelayUrl>,
}

impl NativeEndpoint {
    fn connection(&self, inner: Connection) -> Arc<NativeConnection> {
        self.children.connections.track(Arc::new(NativeConnection {
            peer_id: inner.remote_id(),
            inner: RwLock::new(Some(inner)),
            children: self.children.clone(),
        }))
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl NativeEndpoint {
    #[uniffi::constructor]
    pub async fn bind(
        alpn: Vec<u8>,
        secret_key: Option<Vec<u8>>,
        relay_urls: Vec<String>,
    ) -> Result<Arc<Self>, BridgeError> {
        #[cfg(target_os = "android")]
        if !android::INITIALIZED.is_completed() {
            return Err(invalid(
                "Call IrohAndroid.initialize(context) before binding an endpoint",
            ));
        }
        if !(1..=255).contains(&alpn.len()) {
            return Err(invalid("ALPN must contain 1 to 255 bytes"));
        }
        let allowed_relays = relay_urls
            .iter()
            .map(|s| relay_url(s))
            .collect::<Result<BTreeSet<_>, _>>()?;
        let relay_mode = if allowed_relays.is_empty() {
            RelayMode::Disabled
        } else {
            RelayMode::custom(allowed_relays.iter().cloned())
        };
        let mut builder = Endpoint::builder(presets::Minimal)
            .dns_resolver(
                iroh::dns::DnsResolver::builder()
                    .with_system_defaults()
                    .disable_fallback()
                    .build(),
            )
            .relay_mode(relay_mode)
            .alpns(vec![alpn.clone()]);
        if let Some(key) = secret_key {
            let bytes = key
                .as_slice()
                .try_into()
                .map_err(|_| invalid("Secret key must contain 32 bytes"))?;
            builder = builder.secret_key(SecretKey::from_bytes(bytes));
        }
        let inner = builder.bind().await.map_err(transport)?;
        Ok(Arc::new(Self {
            id: inner.id(),
            inner: RwLock::new(Some(inner)),
            closing: CancellationToken::new(),
            children: Arc::default(),
            alpn,
            allowed_relays,
        }))
    }

    pub fn id(&self) -> String {
        self.id.to_string()
    }

    pub fn current_address(&self) -> NativeAddress {
        // A writer only holds this lock while shutting down. A closed endpoint
        // retains its identity but has no more dialable addresses.
        let addr = self
            .inner
            .try_read()
            .ok()
            .and_then(|inner| inner.as_ref().map(Endpoint::addr))
            .unwrap_or_else(|| EndpointAddr::new(self.id));
        NativeAddress {
            id: addr.id.to_string(),
            ip_addresses: addr.ip_addrs().map(ToString::to_string).collect(),
            relay_urls: addr.relay_urls().map(ToString::to_string).collect(),
        }
    }

    pub async fn dial(&self, peer: NativeAddress) -> Result<Arc<NativeConnection>, BridgeError> {
        let address = peer.into_addr(&self.allowed_relays)?;
        let endpoint = self.inner.read().await;
        let endpoint = endpoint.as_ref().ok_or(BridgeError::Closed)?;
        let inner = self
            .closing
            .run_until_cancelled(endpoint.connect(address, &self.alpn))
            .await
            .ok_or(BridgeError::Closed)?
            .map_err(transport)?;
        Ok(self.connection(inner))
    }

    pub async fn accept(&self) -> Result<Arc<NativeConnection>, BridgeError> {
        let endpoint = self.inner.read().await;
        let endpoint = endpoint.as_ref().ok_or(BridgeError::Closed)?;
        let inner = self
            .closing
            .run_until_cancelled(async {
                let incoming = endpoint.accept().await.ok_or(BridgeError::Closed)?;
                incoming.await.map_err(transport)
            })
            .await
            .ok_or(BridgeError::Closed)??;
        Ok(self.connection(inner))
    }

    pub async fn shutdown(&self) {
        // Wake pending handshakes first. The writer then owns the last Endpoint
        // and serializes shutdown callers until close and drop both finish.
        self.closing.cancel();
        let mut endpoint = self.inner.write().await;
        if let Some(inner) = endpoint.as_ref() {
            inner.close().await;
            for connection in self.children.connections.take() {
                // Active handshakes and stream accepts complete when iroh closes.
                // Wait for the final stream registration before taking the stream list.
                connection.inner.write().await.take();
            }
            for stream in self.children.streams.take() {
                stream.cancel().await;
            }
            *endpoint = None;
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum NativePath {
    NoSelection,
    Direct,
    Relay,
}

#[derive(uniffi::Object)]
pub struct NativeConnection {
    inner: RwLock<Option<Connection>>,
    peer_id: EndpointId,
    children: Arc<Children>,
}

#[uniffi::export(async_runtime = "tokio")]
impl NativeConnection {
    pub fn peer_id(&self) -> String {
        self.peer_id.to_string()
    }

    // Each collector starts with the current snapshot. Re-subscribing with the
    // previous value also catches a state change between consecutive FFI calls.
    pub async fn next_path(&self, previous: Option<NativePath>) -> Option<NativePath> {
        let inner = self.inner.read().await;
        let mut paths = inner.as_ref()?.paths_stream();
        while let Some(snapshot) = paths.next().await {
            let selected = match snapshot.iter().find(|p| p.is_selected()) {
                Some(p) if p.is_ip() => NativePath::Direct,
                Some(p) if p.is_relay() => NativePath::Relay,
                _ => NativePath::NoSelection,
            };
            if Some(selected) != previous {
                return Some(selected);
            }
        }
        None
    }

    pub async fn open_bi(&self) -> Result<Arc<NativeStream>, BridgeError> {
        let inner = self.inner.read().await;
        let connection = inner.as_ref().ok_or(BridgeError::Closed)?;
        let halves = connection.open_bi().await.map_err(transport)?;
        Ok(self.children.streams.track(NativeStream::new(halves)))
    }

    pub async fn accept_bi(&self) -> Result<Arc<NativeStream>, BridgeError> {
        let inner = self.inner.read().await;
        let connection = inner.as_ref().ok_or(BridgeError::Closed)?;
        let halves = connection.accept_bi().await.map_err(transport)?;
        Ok(self.children.streams.track(NativeStream::new(halves)))
    }

    pub fn close_connection(&self) {
        if let Ok(guard) = self.inner.try_read()
            && let Some(inner) = guard.as_ref()
        {
            inner.close(0u32.into(), b"");
        }
    }
}

#[cfg(test)]
mod tests;
