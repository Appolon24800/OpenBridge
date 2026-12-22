//! The two Bluetooth services the watch's internet proxy dials, in front of the relay.
//!
//! The Galaxy Watch6 Classic dials the older Flow service; Flow15 is served as well. Only the chosen
//! watch may attach. A listener lives as long as the companion service and the switch. When Bluetooth
//! restarts, Android closes the listening sockets: the listeners then wait for Bluetooth instead of
//! trying again and again.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::Duration;

use openbridge_proxy::{Peer, Relay, FLOW15_NAME, FLOW15_UUID, FLOW_NAME, FLOW_UUID};

use crate::platform::{Arg, Phone, PlatformError};

/// Between two tries when Android refuses to listen while Bluetooth is on.
const RETRY: Duration = Duration::from_secs(3);

struct State {
    open: bool,
    bluetooth: bool,
    /// The listening sockets, by listener.
    sockets: [Option<i32>; 2],
}

struct Shared {
    phone: Phone,
    watch: String,
    relay: Relay,
    /// Set once traffic was reported, until [`Internet::notice_traffic`].
    noticed: Arc<AtomicBool>,
    state: Mutex<State>,
    changed: Condvar,
    failed: Box<dyn Fn(Option<PlatformError>) + Send + Sync>,
}

pub struct Internet(Arc<Shared>);

impl Internet {
    /// `failed` hears why the listeners cannot listen, and `None` once they do.
    pub fn start(
        phone: Phone,
        watch: String,
        bluetooth: bool,
        relay: Relay,
        noticed: Arc<AtomicBool>,
        failed: impl Fn(Option<PlatformError>) + Send + Sync + 'static,
    ) -> Self {
        let shared = Arc::new(Shared {
            phone,
            watch,
            relay,
            noticed,
            state: Mutex::new(State {
                open: true,
                bluetooth,
                sockets: [None; 2],
            }),
            changed: Condvar::new(),
            failed: Box::new(failed),
        });
        for (index, service) in [(FLOW_NAME, FLOW_UUID), (FLOW15_NAME, FLOW15_UUID)].into_iter().enumerate() {
            let shared = shared.clone();
            thread::Builder::new()
                .name(format!("listen-{}", service.0))
                .spawn(move || shared.listen(index, service))
                .expect("a thread");
        }
        Self(shared)
    }

    pub fn network_changed(&self) {
        self.0.relay.network_changed();
    }

    /// Bytes relayed since the start.
    pub fn relayed(&self) -> i64 {
        self.0.relay.relayed_bytes() as i64
    }

    /// The next traffic is reported again.
    pub fn notice_traffic(&self) {
        self.0.noticed.store(false, Ordering::Relaxed);
    }

    pub fn bluetooth(&self, on: bool) {
        let mut state = self.0.state.lock().unwrap();
        state.bluetooth = on;
        if !on {
            // The stack has closed them, or does so now. This ends an accept that did not notice.
            self.0.close_sockets(&mut state);
        }
        self.0.changed.notify_all();
    }
}

impl Drop for Internet {
    fn drop(&mut self) {
        let mut state = self.0.state.lock().unwrap();
        state.open = false;
        self.0.close_sockets(&mut state);
        self.0.changed.notify_all();
        drop(state);
        self.0.relay.close();
    }
}

impl Shared {
    fn close_sockets(&self, state: &mut State) {
        for handle in state.sockets.iter_mut().filter_map(Option::take) {
            self.phone.close(handle);
        }
    }

    fn listen(&self, index: usize, (name, uuid): (&str, &str)) {
        while self.wait_for_bluetooth() {
            let socket = match self.phone.0.number("listenRfcomm", &[Arg::Text(name), Arg::Text(uuid)]) {
                Ok(socket) => socket,
                Err(e) => {
                    (self.failed)(Some(e));
                    self.pause();
                    continue;
                }
            };
            {
                let mut state = self.state.lock().unwrap();
                if !state.open || !state.bluetooth {
                    self.phone.close(socket);
                    continue;
                }
                state.sockets[index] = Some(socket);
            }
            (self.failed)(None);
            while let Ok(peer) = self.phone.0.number("accept", &[Arg::Int(socket)]) {
                self.attach(peer, uuid == FLOW_UUID);
            }
            let mut state = self.state.lock().unwrap();
            if state.sockets[index].take().is_some() {
                // The socket died on its own. The next one is opened at once, so that a watch that dials now
                // finds it. While Bluetooth restarts that fails, and the pause above applies.
                self.phone.close(socket);
            }
        }
    }

    fn attach(&self, handle: i32, legacy: bool) {
        let address = self.phone.0.text("remoteAddress", &[Arg::Int(handle)]).unwrap_or_default();
        if !address.eq_ignore_ascii_case(&self.watch) {
            self.phone.close(handle);
            return;
        }
        let stream = self.phone.0.clone().stream(handle);
        self.relay.accept(
            Peer {
                reader: stream.reader,
                writer: stream.writer,
                closer: stream.closer,
            },
            legacy,
        );
    }

    /// False once closed.
    fn wait_for_bluetooth(&self) -> bool {
        let state = self
            .changed
            .wait_while(self.state.lock().unwrap(), |s| s.open && !s.bluetooth)
            .unwrap();
        state.open
    }

    fn pause(&self) {
        let state = self.state.lock().unwrap();
        let _ = self.changed.wait_timeout_while(state, RETRY, |s| s.open && s.bluetooth).unwrap();
    }
}
