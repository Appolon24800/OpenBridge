//! When the foreground service and the session run.
//!
//! The engine keeps the facts in [`Link`] and asks for the [`next`](Link::next) step after each change,
//! until there is none. Every order of events (a connect during a disconnect, a boot, a service the
//! system stopped, a permission given later) therefore ends in the same place.

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Service {
    #[default]
    Off,
    /// Asked for. Android ends the app if the service is stopped before it is in the foreground.
    Starting,
    Up,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Session {
    #[default]
    Idle,
    Running,
    Ending,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Step {
    StartService,
    StopService,
    Connect,
    Disconnect,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Link {
    /// The user wants the watch connected. Kept across restarts.
    pub wanted: bool,
    pub has_watch: bool,
    /// Nearby devices is allowed. Without it the link waits, and goes on once it is.
    pub nearby: bool,
    /// The transfer request over Bluetooth LE runs. It needs the service and no session.
    pub transfer: bool,
    /// Android refused to start the service in the background. The next resume tries again.
    pub refused: bool,
    pub service: Service,
    pub session: Session,
}

impl Link {
    fn connect(&self) -> bool {
        self.wanted && self.has_watch && self.nearby && !self.transfer
    }

    pub fn next(&self) -> Option<Step> {
        let connect = self.connect();
        match (self.session, self.service) {
            (Session::Running, Service::Up) if connect => None,
            // A session never runs without the service: Android would freeze it.
            (Session::Running, _) => Some(Step::Disconnect),
            (Session::Ending, _) | (_, Service::Starting) => None,
            (Session::Idle, Service::Up) if connect => Some(Step::Connect),
            (Session::Idle, Service::Up) if !self.transfer => Some(Step::StopService),
            (Session::Idle, Service::Off) if (connect || self.transfer) && !self.refused => Some(Step::StartService),
            _ => None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ready() -> Link {
        Link {
            wanted: true,
            has_watch: true,
            nearby: true,
            ..Default::default()
        }
    }
    fn up() -> Link {
        Link {
            service: Service::Up,
            session: Session::Running,
            ..ready()
        }
    }

    #[test]
    fn a_connect_starts_the_service_first() {
        let mut l = ready();
        assert_eq!(l.next(), Some(Step::StartService));
        l.service = Service::Starting;
        assert_eq!(l.next(), None);
        l.service = Service::Up;
        assert_eq!(l.next(), Some(Step::Connect));
        l.session = Session::Running;
        assert_eq!(l.next(), None);
    }

    #[test]
    fn a_disconnect_ends_the_session_then_the_service() {
        let mut l = Link { wanted: false, ..up() };
        assert_eq!(l.next(), Some(Step::Disconnect));
        l.session = Session::Ending;
        assert_eq!(l.next(), None);
        l.session = Session::Idle;
        assert_eq!(l.next(), Some(Step::StopService));
    }

    #[test]
    fn a_connect_during_a_disconnect_connects_again() {
        let mut l = Link {
            session: Session::Ending,
            ..up()
        };
        assert_eq!(l.next(), None);
        l.session = Session::Idle;
        assert_eq!(l.next(), Some(Step::Connect));
    }

    #[test]
    fn a_disconnect_while_the_service_starts_waits_for_it() {
        let mut l = Link {
            wanted: false,
            service: Service::Starting,
            ..ready()
        };
        assert_eq!(l.next(), None);
        l.service = Service::Up;
        assert_eq!(l.next(), Some(Step::StopService));
    }

    #[test]
    fn a_missing_permission_waits_and_then_goes_on() {
        let mut l = Link { nearby: false, ..ready() };
        assert_eq!(l.next(), None);
        l.nearby = true;
        assert_eq!(l.next(), Some(Step::StartService));
        assert_eq!(Link { nearby: false, ..up() }.next(), Some(Step::Disconnect));
    }

    #[test]
    fn nothing_starts_without_a_watch_or_a_wish() {
        assert_eq!(
            Link {
                has_watch: false,
                ..ready()
            }
            .next(),
            None
        );
        assert_eq!(Link { wanted: false, ..ready() }.next(), None);
    }

    #[test]
    fn a_service_the_system_stopped_takes_the_session_along_and_comes_back() {
        let mut l = Link {
            service: Service::Off,
            ..up()
        };
        assert_eq!(l.next(), Some(Step::Disconnect));
        l.session = Session::Idle;
        assert_eq!(l.next(), Some(Step::StartService));
        l.refused = true;
        assert_eq!(l.next(), None);
    }

    #[test]
    fn a_transfer_request_has_the_service_to_itself() {
        let mut l = Link {
            wanted: false,
            transfer: true,
            ..ready()
        };
        assert_eq!(l.next(), Some(Step::StartService));
        l.service = Service::Up;
        assert_eq!(l.next(), None);
        l.transfer = false;
        assert_eq!(l.next(), Some(Step::StopService));
    }
}
