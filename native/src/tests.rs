use std::time::Duration;

use super::*;
use tokio::time::timeout;

const ALPN: &[u8] = b"iroh-kmp/test/1";
const DEADLINE: Duration = Duration::from_secs(15);

async fn bind(alpn: &[u8], seed: Option<u8>) -> Arc<NativeEndpoint> {
    NativeEndpoint::bind(alpn.to_vec(), seed.map(|b| vec![b; 32]), vec![])
        .await
        .unwrap()
}

fn loopback(endpoint: &NativeEndpoint) -> NativeAddress {
    let port = endpoint
        .inner
        .try_read()
        .unwrap()
        .as_ref()
        .unwrap()
        .bound_sockets()
        .into_iter()
        .find(|ip| ip.is_ipv4())
        .unwrap()
        .port();
    NativeAddress {
        id: endpoint.id(),
        ip_addresses: vec![format!("127.0.0.1:{port}")],
        relay_urls: vec![],
    }
}

async fn connect(
    a: &NativeEndpoint,
    b: &NativeEndpoint,
) -> (Arc<NativeConnection>, Arc<NativeConnection>) {
    tokio::try_join!(a.dial(loopback(b)), b.accept()).unwrap()
}

#[tokio::test]
async fn duplex_stream_authenticates_both_ends_and_preserves_half_close() {
    timeout(DEADLINE, async {
        let a = bind(ALPN, None).await;
        let b = bind(ALPN, Some(7)).await;
        assert_ne!(a.id(), b.id());
        assert_eq!(b.id(), SecretKey::from_bytes(&[7; 32]).public().to_string());
        assert_eq!(a.id(), a.current_address().id);
        assert!(a.current_address().relay_urls.is_empty());

        let (client, server) = connect(&a, &b).await;
        assert_eq!(client.peer_id(), b.id());
        assert_eq!(server.peer_id(), a.id());
        assert_eq!(
            client.next_path(Some(NativePath::NoSelection)).await,
            Some(NativePath::Direct)
        );

        let tx = client.open_bi().await.unwrap();
        tx.write_chunk(b"ping".to_vec()).await.unwrap();
        let rx = server.accept_bi().await.unwrap();
        assert_eq!(rx.read(1).await.unwrap().unwrap(), b"p");
        tx.finish_write().await.unwrap();
        let mut tail = vec![];
        while let Some(chunk) = rx.read(2).await.unwrap() {
            assert!(!chunk.is_empty() && chunk.len() <= 2);
            tail.extend(chunk);
        }
        assert_eq!(tail, b"ing");
        rx.write_chunk(b"ok".to_vec()).await.unwrap();
        rx.finish_write().await.unwrap();
        assert_eq!(tx.read(i32::MAX).await.unwrap().unwrap(), b"ok");
        assert!(tx.read(1).await.unwrap().is_none());

        let (pending_accept, ()) = tokio::join!(server.accept_bi(), async {
            client.close_connection();
        });
        assert!(pending_accept.is_err());
        assert_eq!(client.next_path(Some(NativePath::Direct)).await, None);
        let ((), ()) = tokio::join!(a.shutdown(), b.shutdown());
        let rebound = bind(ALPN, Some(7)).await;
        assert_eq!(rebound.id(), b.id());
        rebound.shutdown().await;
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn cancel_interrupts_a_read_holding_the_receive_lock() {
    timeout(DEADLINE, async {
        let a = bind(ALPN, None).await;
        let b = bind(ALPN, None).await;
        let (client, server) = connect(&a, &b).await;
        let stream = client.open_bi().await.unwrap();
        stream.write_chunk(vec![1]).await.unwrap();
        let peer = server.accept_bi().await.unwrap();

        // Poll until the no-data read holds the receive lock, then race cancel against it.
        let mut read = Box::pin(stream.read(1));
        assert!(
            std::future::poll_fn(|cx| std::task::Poll::Ready(read.as_mut().poll(cx).is_pending()))
                .await
        );
        let (result, ()) = tokio::join!(read, stream.cancel());
        assert!(matches!(result, Err(BridgeError::Closed)));
        assert!(matches!(stream.read(1).await, Err(BridgeError::Closed)));
        assert!(matches!(
            stream.write_chunk(vec![2]).await,
            Err(BridgeError::Closed)
        ));
        assert!(matches!(
            stream.read(0).await,
            Err(BridgeError::InvalidInput { .. })
        ));
        // The peer may drain ordered bytes queued before the reset.
        while let Ok(Some(_)) = peer.read(8).await {}
        peer.cancel().await;
        let ((), ()) = tokio::join!(a.shutdown(), b.shutdown());
    })
    .await
    .unwrap();
}

#[test]
fn every_peer_relay_must_be_allowlisted_even_when_direct_candidates_exist() {
    let id = SecretKey::from_bytes(&[1; 32]).public().to_string();
    let peer = |relays: &[&str]| NativeAddress {
        id: id.clone(),
        ip_addresses: vec!["127.0.0.1:1234".into()],
        relay_urls: relays.iter().map(|s| s.to_string()).collect(),
    };
    let relays = BTreeSet::from([relay_url("https://relay.example").unwrap()]);
    let mixed = peer(&["https://relay.example/", "https://other.example"]);
    assert!(mixed.into_addr(&relays).is_err());
    assert!(
        peer(&["https://relay.example/"])
            .into_addr(&BTreeSet::new())
            .is_err()
    );
    let allowed = peer(&["https://relay.example/"])
        .into_addr(&relays)
        .unwrap();
    assert_eq!(allowed.relay_urls().count(), 1);
    assert_eq!(allowed.ip_addrs().count(), 1);
    for invalid_url in [
        "invalid",
        "file:///bad",
        "https://u:p@relay.example",
        "https://relay.example?x",
        "https://relay.example/#fragment",
    ] {
        assert!(relay_url(invalid_url).is_err());
    }
    let mut empty = peer(&[]);
    empty.ip_addresses.clear();
    assert!(empty.into_addr(&relays).is_err());
    let mut bad_ip = peer(&[]);
    bad_ip.ip_addresses = vec!["example.com:1234".into()];
    assert!(bad_ip.into_addr(&relays).is_err());
}

#[tokio::test]
async fn handshake_rejects_wrong_id_and_wrong_alpn() {
    timeout(DEADLINE, async {
        let a = bind(ALPN, None).await;
        let b = bind(ALPN, None).await;
        let mut wrong = loopback(&b);
        wrong.id = SecretKey::from_bytes(&[9; 32]).public().to_string();
        let (dial, accept) = tokio::join!(a.dial(wrong), b.accept());
        assert!(dial.is_err() && accept.is_err());

        let c = bind(b"different", None).await;
        let (dial, accept) = tokio::join!(a.dial(loopback(&c)), c.accept());
        assert!(dial.is_err() && accept.is_err());
        let ((), (), ()) = tokio::join!(a.shutdown(), b.shutdown(), c.shutdown());
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn shutdown_wakes_accept_and_invalid_configuration_is_rejected() {
    timeout(DEADLINE, async {
        assert!(NativeEndpoint::bind(vec![], None, vec![]).await.is_err());
        assert!(
            NativeEndpoint::bind(ALPN.to_vec(), Some(vec![1]), vec![])
                .await
                .is_err()
        );
        let ep = bind(ALPN, None).await;
        let (accept, ()) = tokio::join!(ep.accept(), ep.shutdown());
        assert!(matches!(accept, Err(BridgeError::Closed)));
    })
    .await
    .unwrap();
}

/// Run against an iroh-relay 1.5 server, e.g. IROH_KMP_TEST_RELAY=http://127.0.0.1:3340/ .
#[tokio::test]
#[ignore = "requires an explicitly supplied running relay in IROH_KMP_TEST_RELAY"]
async fn self_hosted_relay_carries_data_with_no_direct_path() {
    timeout(Duration::from_secs(30), async {
        let url = relay_url(&std::env::var("IROH_KMP_TEST_RELAY").unwrap()).unwrap();
        // Only the reference endpoint disables UDP. The bridge uses the same public
        // API as a consumer and can only reach this peer via the configured relay.
        let peer = Endpoint::builder(presets::Minimal)
            .relay_mode(RelayMode::custom([url.clone()]))
            .clear_ip_transports()
            .alpns(vec![ALPN.to_vec()])
            .bind()
            .await
            .unwrap();
        peer.online().await;
        let endpoint = NativeEndpoint::bind(ALPN.to_vec(), None, vec![url.to_string()])
            .await
            .unwrap();
        let address = NativeAddress {
            id: peer.id().to_string(),
            ip_addresses: vec![],
            relay_urls: vec![url.to_string()],
        };
        let (outgoing, incoming) = tokio::join!(endpoint.dial(address), async {
            peer.accept().await.unwrap().await.unwrap()
        });
        let outgoing = outgoing.unwrap();
        assert_eq!(incoming.remote_id().to_string(), endpoint.id());
        assert_eq!(outgoing.peer_id(), peer.id().to_string());
        assert_eq!(
            outgoing.next_path(Some(NativePath::NoSelection)).await,
            Some(NativePath::Relay)
        );
        let stream = outgoing.open_bi().await.unwrap();
        stream.write_chunk(b"relayed".to_vec()).await.unwrap();
        stream.finish_write().await.unwrap();
        let (mut send, mut recv) = incoming.accept_bi().await.unwrap();
        assert_eq!(recv.read_to_end(8).await.unwrap(), b"relayed");
        send.write_all(b"ok").await.unwrap();
        send.finish().unwrap();
        assert_eq!(stream.read(2).await.unwrap().unwrap(), b"ok");
        assert!(stream.read(2).await.unwrap().is_none());
        outgoing.close_connection();
        tokio::join!(endpoint.shutdown(), peer.close());
    })
    .await
    .unwrap();
}

#[tokio::test]
#[ignore = "requires an explicitly supplied running relay in IROH_KMP_TEST_RELAY"]
async fn relay_bootstrap_discovers_a_direct_path() {
    timeout(Duration::from_secs(30), async {
        let url = std::env::var("IROH_KMP_TEST_RELAY").unwrap();
        let bind_peer = || NativeEndpoint::bind(ALPN.to_vec(), None, vec![url.clone()]);
        let (a, b) = tokio::try_join!(bind_peer(), bind_peer()).unwrap();
        b.inner.read().await.as_ref().unwrap().online().await;
        let mut peer = b.current_address();
        peer.ip_addresses.clear();
        assert_eq!(peer.relay_urls.len(), 1);
        let (client, server) = tokio::try_join!(a.dial(peer), b.accept()).unwrap();
        let mut previous = None;
        loop {
            let current = client.next_path(previous).await.expect("connection closed");
            if current == NativePath::Direct {
                break;
            }
            previous = Some(current);
        }
        let stream = client.open_bi().await.unwrap();
        stream.write_chunk(b"direct".to_vec()).await.unwrap();
        stream.finish_write().await.unwrap();
        let incoming = server.accept_bi().await.unwrap();
        assert_eq!(incoming.read(6).await.unwrap().unwrap(), b"direct");
        let ((), ()) = tokio::join!(a.shutdown(), b.shutdown());
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn shutdown_releases_udp_port_while_wrapper_is_retained() {
    timeout(DEADLINE, async {
        let endpoint = bind(ALPN, None).await;
        let peer = bind(ALPN, None).await;
        let (client, server) = connect(&peer, &endpoint).await;
        let stream = client.open_bi().await.unwrap();
        stream.write_chunk(vec![1]).await.unwrap();
        let retained_stream = server.accept_bi().await.unwrap();
        assert_eq!(retained_stream.read(1).await.unwrap(), Some(vec![1]));
        let socket = endpoint
            .inner
            .read()
            .await
            .as_ref()
            .unwrap()
            .bound_sockets()
            .into_iter()
            .find(SocketAddr::is_ipv4)
            .unwrap();
        let attempt = || std::net::UdpSocket::bind(socket);
        assert_eq!(attempt().unwrap_err().kind(), std::io::ErrorKind::AddrInUse);
        let shutdown_and_rebind = async || {
            endpoint.shutdown().await;
            drop(attempt().expect("shutdown returned with UDP port still bound"));
        };
        let (accept, read, accept_bi, (), (), ()) = tokio::join!(
            biased;
            endpoint.accept(),
            retained_stream.read(1),
            server.accept_bi(),
            shutdown_and_rebind(),
            shutdown_and_rebind(),
            async { server.close_connection(); },
        );
        assert!(matches!(accept, Err(BridgeError::Closed)));
        assert!(read.is_err());
        assert!(accept_bi.is_err());
        shutdown_and_rebind().await;
        assert!(matches!(endpoint.accept().await, Err(BridgeError::Closed)));
        assert!(endpoint.current_address().ip_addresses.is_empty());
        assert!(retained_stream.read(1).await.is_err());
        assert!(server.open_bi().await.is_err());
        client.inner.read().await.as_ref().unwrap().closed().await;
        peer.shutdown().await;
    })
    .await
    .unwrap();
}
