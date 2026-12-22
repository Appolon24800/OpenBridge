//! Notices a watch that is connected over the data layer and never attached its internet proxy.
//!
//! A healthy watch dials the proxy within four seconds of each Bluetooth link: its system starts
//! `sysproxy` when the companion's link comes up (watch log 00:54:27 and 19:12:54 on 2026-11-29). It
//! stops the proxy when the data-layer socket closes, and drops the link half a second later. If a
//! proxy session was still open then, the proxy is still being torn down when the link returns, and the
//! watch marks it "already running, set connected" without a socket. It then does not dial again until
//! its proxy has fully stopped and a new link comes up. An update of OpenBridge does that: the process
//! dies with its proxy session open and is back within two seconds (19:21:28 to 19:21:32, then no proxy
//! session for three hours). See status/2026-11-29-proxy-stuck-after-update.md.
//!
//! The cure is a new link while no proxy session exists, so the watchdog asks for one bounce of the
//! data-layer session.

use std::time::{Duration, Instant};

/// The watch took up to four seconds, service record lookup included. Twenty leaves room.
pub const GRACE: Duration = Duration::from_secs(20);

/// Bounces in a row before a watch that does not dial for its own reasons is left alone.
pub const MAX_BOUNCES: u32 = 2;

pub struct ProxyWatchdog {
    clock: Box<dyn Fn() -> Instant + Send + Sync>,
    session_up_at: Option<Instant>,
    listening_at: Option<Instant>,
    /// A proxy session was accepted since the data-layer session came up.
    attached: bool,
    bounces: u32,
}

impl Default for ProxyWatchdog {
    fn default() -> Self {
        Self::new(Instant::now)
    }
}

impl ProxyWatchdog {
    pub fn new(clock: impl Fn() -> Instant + Send + Sync + 'static) -> Self {
        Self {
            clock: Box::new(clock),
            session_up_at: None,
            listening_at: None,
            attached: false,
            bounces: 0,
        }
    }

    /// The data-layer session is connected.
    pub fn session_up(&mut self) {
        if self.session_up_at.is_none() {
            self.session_up_at = Some((self.clock)());
            // The proxy of the old link says nothing about the new one.
            self.attached = false;
        }
    }

    /// The data-layer session is no longer connected.
    pub fn session_down(&mut self) {
        self.session_up_at = None;
    }

    pub fn listening(&mut self) {
        if self.listening_at.is_none() {
            self.listening_at = Some((self.clock)());
        }
    }

    pub fn not_listening(&mut self) {
        self.listening_at = None;
    }

    /// The relay accepted a proxy session. It gives the bounces back: the service runs for days, and
    /// the stuck state can come again with any later link.
    pub fn proxy_session(&mut self) {
        self.attached = true;
        self.bounces = 0;
    }

    /// When a bounce becomes due, or `None` when none is pending.
    pub fn deadline(&self) -> Option<Instant> {
        let both_up = self.session_up_at?.max(self.listening_at?);
        (!self.attached && self.bounces < MAX_BOUNCES).then(|| both_up + GRACE)
    }

    /// True when a bounce is due now. Each `true` uses one of [`MAX_BOUNCES`].
    pub fn take_bounce(&mut self) -> bool {
        let due = self.deadline().is_some_and(|due| (self.clock)() >= due);
        if due {
            self.bounces += 1;
        }
        due
    }

    /// The watch is connected, the listener listens, and no bounce is left.
    pub fn gave_up(&self) -> bool {
        self.session_up_at.is_some() && self.listening_at.is_some() && !self.attached && self.bounces >= MAX_BOUNCES
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, Mutex};

    /// A clock moved by hand.
    #[derive(Clone)]
    struct Hand(Arc<Mutex<Instant>>);

    impl Hand {
        fn now(&self) -> Instant {
            *self.0.lock().unwrap()
        }
        fn advance(&self, millis: u64) {
            *self.0.lock().unwrap() += Duration::from_millis(millis);
        }
    }

    fn watchdog() -> (ProxyWatchdog, Hand) {
        let hand = Hand(Arc::new(Mutex::new(Instant::now())));
        let clock = hand.clone();
        (ProxyWatchdog::new(move || clock.now()), hand)
    }

    #[test]
    fn a_watch_that_attaches_its_proxy_is_left_alone() {
        let (mut dog, clock) = watchdog();
        dog.listening();
        dog.session_up();
        clock.advance(4_000);
        dog.proxy_session();
        clock.advance(60_000);
        assert_eq!(dog.deadline(), None);
        assert!(!dog.take_bounce());
        assert!(!dog.gave_up());
    }

    #[test]
    fn a_connected_watch_without_proxy_is_bounced_after_the_grace_period() {
        let (mut dog, clock) = watchdog();
        dog.listening();
        dog.session_up();
        assert_eq!(dog.deadline(), Some(clock.now() + GRACE));
        clock.advance(19_999);
        assert!(!dog.take_bounce());
        clock.advance(1);
        assert!(dog.take_bounce());
    }

    #[test]
    fn the_grace_period_starts_when_both_are_up() {
        let (mut dog, clock) = watchdog();
        dog.session_up();
        clock.advance(2_000);
        dog.listening();
        assert_eq!(dog.deadline(), Some(clock.now() + GRACE));

        clock.advance(3_000);
        dog.not_listening();
        assert_eq!(dog.deadline(), None, "nothing to attach to while the listener is down");
        dog.listening();
        assert_eq!(dog.deadline(), Some(clock.now() + GRACE));
    }

    #[test]
    fn nothing_is_asked_while_the_session_is_not_up() {
        let (mut dog, clock) = watchdog();
        dog.listening();
        dog.session_up();
        dog.session_down();
        clock.advance(40_000);
        assert_eq!(dog.deadline(), None);
        assert!(!dog.take_bounce());

        dog.session_up();
        assert_eq!(dog.deadline(), Some(clock.now() + GRACE), "a new session gets its own grace period");
    }

    #[test]
    fn a_proxy_session_of_an_earlier_session_does_not_count_for_the_next() {
        let (mut dog, clock) = watchdog();
        dog.listening();
        dog.session_up();
        dog.proxy_session();
        dog.session_down();
        dog.session_up();
        assert_eq!(dog.deadline(), Some(clock.now() + GRACE));
    }

    #[test]
    fn it_bounces_twice_and_then_gives_up() {
        let (mut dog, clock) = watchdog();
        dog.listening();
        for _ in 0..MAX_BOUNCES {
            dog.session_up();
            clock.advance(20_000);
            assert!(dog.take_bounce());
            dog.session_down();
        }
        dog.session_up();
        clock.advance(20_000);
        assert!(!dog.take_bounce(), "no third bounce");
        assert!(dog.gave_up());

        dog.proxy_session();
        assert!(!dog.gave_up(), "a watch that attaches after all is not given up on");
    }

    #[test]
    fn an_attached_proxy_gives_the_bounces_back() {
        let (mut dog, clock) = watchdog();
        dog.listening();
        for round in 0..3 {
            for _ in 0..MAX_BOUNCES {
                dog.session_up();
                clock.advance(20_000);
                assert!(dog.take_bounce(), "stuck link {round}");
                dog.session_down();
            }
            // The watch attaches on the next link, which later gets stuck again.
            dog.session_up();
            dog.proxy_session();
            dog.session_down();
        }
    }
}
