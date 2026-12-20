use std::time::{Duration, Instant};

pub(crate) const MAX_RECOVERY_ATTEMPTS: usize = 3;

#[derive(Default)]
pub(crate) struct RecoveryState {
    attempts: usize,
    next_attempt: Option<Instant>,
    validation_failures: usize,
    primary_successes: usize,
    last_primary_success: Option<Instant>,
}

impl RecoveryState {
    pub(crate) fn awaiting_confirmation(&self) -> bool {
        self.validation_failures == 1
    }

    pub(crate) fn primary_ready(&mut self, healthy: bool, now: Instant) -> bool {
        if !healthy {
            self.primary_successes = 0;
            self.last_primary_success = None;
        } else if self
            .last_primary_success
            .is_none_or(|last| now.duration_since(last) >= Duration::from_secs(15))
        {
            self.last_primary_success = Some(now);
            self.primary_successes += 1;
        }
        if self.primary_successes < 3 {
            return false;
        }
        self.primary_successes = 0;
        self.last_primary_success = None;
        true
    }

    /// A transient timeout at the check sites must not tear down a live tunnel.
    pub(crate) fn record_health(&mut self, healthy: bool) -> bool {
        if !healthy {
            self.primary_successes = 0;
            self.last_primary_success = None;
        }
        self.validation_failures = if healthy {
            0
        } else {
            self.validation_failures.saturating_add(1)
        };
        self.validation_failures >= 2
    }
    pub(crate) fn is_due(&self) -> bool {
        self.attempts < MAX_RECOVERY_ATTEMPTS
            && self
                .next_attempt
                .is_some_and(|deadline| Instant::now() >= deadline)
    }

    pub(crate) fn begin_attempt(&mut self) -> Option<usize> {
        if !self.is_due() {
            return None;
        }
        self.attempts += 1;
        self.next_attempt = None;
        Some(self.attempts)
    }

    pub(crate) fn schedule_after(&mut self, attempt: usize) {
        self.next_attempt = Some(Instant::now() + recovery_delay(attempt));
    }

    /// Coalesces repeated recovery triggers. A new external trigger may start a
    /// fresh bounded cycle only after the previous cycle exhausted its budget.
    pub(crate) fn request_now(&mut self) -> bool {
        if self.next_attempt.is_some() {
            return false;
        }
        if self.attempts >= MAX_RECOVERY_ATTEMPTS {
            self.attempts = 0;
        }
        self.next_attempt = Some(Instant::now());
        true
    }

    pub(crate) fn reset(&mut self) {
        *self = Self::default();
    }
}

pub(crate) fn recovery_delay(attempt: usize) -> Duration {
    match attempt {
        0 | 1 => Duration::from_secs(2),
        2 => Duration::from_secs(5),
        _ => Duration::from_secs(15),
    }
}

#[cfg(test)]
mod tests {
    use super::{recovery_delay, RecoveryState};
    use std::time::Duration;

    #[test]
    fn primary_needs_three_spaced_successes_without_an_outage() {
        let mut state = RecoveryState::default();
        let start = std::time::Instant::now();
        let at = |s| start + Duration::from_secs(s);
        assert!(!state.primary_ready(true, at(0)));
        assert!(!state.primary_ready(true, at(20)));
        assert!(!state.primary_ready(false, at(40)));
        assert!(!state.primary_ready(true, at(60)));
        assert!(!state.primary_ready(true, at(80)));
        state.record_health(false);
        assert!(!state.primary_ready(true, at(100)));
        assert!(!state.primary_ready(true, at(101)));
        assert!(!state.primary_ready(true, at(120)));
        assert!(state.primary_ready(true, at(140)));
        assert!(!state.primary_ready(true, at(160)));
    }

    #[test]
    fn recovery_requires_consecutive_failed_validations() {
        let mut state = RecoveryState::default();
        assert!(!state.record_health(false));
        assert!(state.awaiting_confirmation());
        assert!(!state.record_health(true));
        assert!(!state.awaiting_confirmation());
        assert!(!state.record_health(false));
        assert!(state.record_health(false));
        state.reset();
        assert!(!state.record_health(false));
        assert!(state.record_health(false));
    }

    #[test]
    fn recovery_backoff_is_bounded() {
        assert_eq!(recovery_delay(1), Duration::from_secs(2));
        assert_eq!(recovery_delay(2), Duration::from_secs(5));
        assert_eq!(recovery_delay(3), Duration::from_secs(15));
    }

    #[test]
    fn repeated_triggers_are_coalesced() {
        let mut state = RecoveryState::default();

        assert!(state.request_now());
        assert!(!state.request_now());
        assert_eq!(state.begin_attempt(), Some(1));
    }
}
