use std::sync::Arc;

use iroh::endpoint::{RecvStream, SendStream};
use tokio::sync::Mutex;
use tokio_util::sync::CancellationToken;

use crate::{BridgeError, invalid, transport};

const CHUNK_LIMIT: usize = 64 * 1024;

#[derive(uniffi::Object)]
pub struct NativeStream {
    send: Mutex<Option<SendStream>>,
    recv: Mutex<Option<RecvStream>>,
    cancelled: CancellationToken,
}

impl NativeStream {
    pub(crate) fn new((send, recv): (SendStream, RecvStream)) -> Arc<Self> {
        Arc::new(Self {
            send: Mutex::new(Some(send)),
            recv: Mutex::new(Some(recv)),
            cancelled: CancellationToken::new(),
        })
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl NativeStream {
    pub async fn read(&self, max_bytes: i32) -> Result<Option<Vec<u8>>, BridgeError> {
        if max_bytes < 1 {
            return Err(invalid("maxBytes must be positive"));
        }
        let limit = (max_bytes as usize).min(CHUNK_LIMIT);
        tokio::select! {
            biased;
            _ = self.cancelled.cancelled() => Err(BridgeError::Closed),
            result = async {
                self.recv.lock().await.as_mut().ok_or(BridgeError::Closed)?.read_chunk(limit).await
                    .map(|chunk| chunk.map(|c| c.to_vec())).map_err(transport)
            } => result,
        }
    }

    pub async fn write_chunk(&self, bytes: Vec<u8>) -> Result<(), BridgeError> {
        if bytes.len() > CHUNK_LIMIT {
            return Err(invalid("Write chunk is too large"));
        }
        tokio::select! {
            biased;
            _ = self.cancelled.cancelled() => Err(BridgeError::Closed),
            result = async {
                self.send.lock().await.as_mut().ok_or(BridgeError::Closed)?.write_all(&bytes).await.map_err(transport)
            } => result,
        }
    }

    pub async fn finish_write(&self) -> Result<(), BridgeError> {
        tokio::select! {
            biased;
            _ = self.cancelled.cancelled() => Err(BridgeError::Closed),
            result = async {
                self.send.lock().await.as_mut().ok_or(BridgeError::Closed)?.finish().map_err(transport)
            } => result,
        }
    }

    pub async fn cancel(&self) {
        // Wake in-flight operations before acquiring their stream locks.
        self.cancelled.cancel();
        if let Some(mut send) = self.send.lock().await.take() {
            let _ = send.reset(0u32.into());
        }
        if let Some(mut recv) = self.recv.lock().await.take() {
            let _ = recv.stop(0u32.into());
        }
    }
}
