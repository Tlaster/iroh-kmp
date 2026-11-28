use std::{collections::BTreeSet, net::SocketAddr, sync::Arc};

use iroh::{
    Endpoint, EndpointAddr, EndpointId, RelayMode, RelayUrl, SecretKey,
    endpoint::{Connection, presets},
};
use n0_future::StreamExt;

#[cfg(target_os = "android")]
mod android;
mod stream;
use stream::NativeStream;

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

#[derive(uniffi::Object)]
pub struct NativeEndpoint {
    inner: Endpoint,
    alpn: Vec<u8>,
    allowed_relays: BTreeSet<RelayUrl>,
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
            inner,
            alpn,
            allowed_relays,
        }))
    }

    pub fn id(&self) -> String {
        self.inner.id().to_string()
    }

    pub fn current_address(&self) -> NativeAddress {
        let addr = self.inner.addr();
        NativeAddress {
            id: addr.id.to_string(),
            ip_addresses: addr.ip_addrs().map(ToString::to_string).collect(),
            relay_urls: addr.relay_urls().map(ToString::to_string).collect(),
        }
    }

    pub async fn dial(&self, peer: NativeAddress) -> Result<Arc<NativeConnection>, BridgeError> {
        let address = peer.into_addr(&self.allowed_relays)?;
        let inner = self
            .inner
            .connect(address, &self.alpn)
            .await
            .map_err(transport)?;
        Ok(Arc::new(NativeConnection { inner }))
    }

    pub async fn accept(&self) -> Result<Arc<NativeConnection>, BridgeError> {
        let incoming = self.inner.accept().await.ok_or(BridgeError::Closed)?;
        let inner = incoming.await.map_err(transport)?;
        Ok(Arc::new(NativeConnection { inner }))
    }

    pub async fn shutdown(&self) {
        self.inner.close().await;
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
    inner: Connection,
}

#[uniffi::export(async_runtime = "tokio")]
impl NativeConnection {
    pub fn peer_id(&self) -> String {
        self.inner.remote_id().to_string()
    }

    // Each collector starts with the current snapshot. Re-subscribing with the
    // previous value also catches a state change between consecutive FFI calls.
    pub async fn next_path(&self, previous: Option<NativePath>) -> Option<NativePath> {
        let mut paths = self.inner.paths_stream();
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
        Ok(NativeStream::new(
            self.inner.open_bi().await.map_err(transport)?,
        ))
    }

    pub async fn accept_bi(&self) -> Result<Arc<NativeStream>, BridgeError> {
        Ok(NativeStream::new(
            self.inner.accept_bi().await.map_err(transport)?,
        ))
    }

    pub fn close_connection(&self) {
        self.inner.close(0u32.into(), b"");
    }
}

#[cfg(test)]
mod tests;
