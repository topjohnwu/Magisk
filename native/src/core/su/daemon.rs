use super::db::RootSettings;
use crate::daemon::{AID_APP_START, AID_ROOT, MagiskD, to_app_id, to_user_id};
use crate::db::{DbSettings, MultiuserMode};
use crate::ffi::{SuPolicy, SuRequest, exec_root_shell};
use crate::socket::{IpcRead, UnixSocketExt};
use base::{LoggedResult, ResultExt, WriteExt, debug, error, exit_on_error, libc, warn};
use std::os::fd::{AsRawFd, IntoRawFd};
use std::os::unix::net::{UCred, UnixStream};
use std::sync::Arc;
use std::time::{Duration, Instant};

impl Default for SuRequest {
    fn default() -> Self {
        SuRequest {
            target_uid: AID_ROOT,
            target_pid: -1,
            keep_env: false,
            drop_cap: false,
            command: vec![],
            context: "".to_string(),
            gids: vec![],
        }
    }
}

#[derive(Clone)]
pub struct SuInfo {
    pub(super) uid: i32,
    pub(super) eval_uid: i32,
    pub(super) settings: RootSettings,
    cfg: DbSettings,
    timestamp: Instant,
}

impl Default for SuInfo {
    fn default() -> Self {
        SuInfo {
            uid: -1,
            eval_uid: -1,
            settings: Default::default(),
            cfg: Default::default(),
            timestamp: Instant::now(),
        }
    }
}

impl SuInfo {
    fn allow(uid: i32) -> SuInfo {
        let settings = RootSettings {
            policy: SuPolicy::Allow,
            ..Default::default()
        };
        SuInfo {
            uid,
            settings,
            ..Default::default()
        }
    }

    fn deny(uid: i32) -> SuInfo {
        SuInfo {
            uid,
            ..Default::default()
        }
    }

    fn is_fresh(&self) -> bool {
        self.timestamp.elapsed() < Duration::from_secs(3)
    }

    fn refresh(&self) -> SuInfo {
        SuInfo {
            timestamp: Instant::now(),
            ..self.clone()
        }
    }
}

impl MagiskD {
    pub fn su_daemon_handler(&self, mut client: UnixStream, cred: UCred) {
        debug!(
            "su: request from uid=[{}], pid=[{}], client=[{}]",
            cred.uid,
            cred.pid.unwrap_or(-1),
            client.as_raw_fd()
        );

        let mut req = match client.read_decodable::<SuRequest>().log() {
            Ok(req) => req,
            Err(_) => {
                warn!("su: remote process probably died, abort");
                client.write_pod(&SuPolicy::Deny.repr).ok();
                return;
            }
        };

        let info = self.get_su_info(cred.uid as i32);

        // Talk to su manager
        self.notify_app(&cred, &info, &req);

        match info.settings.policy {
            SuPolicy::Restrict => req.drop_cap = true,
            SuPolicy::Allow => {}
            _ => {
                warn!("su: request rejected ({})", info.uid);
                client.write_pod(&SuPolicy::Deny.repr).ok();
                return;
            }
        }

        // Finish blocking I/O on the request worker before handing off to epoll.
        let Some(monitor) = &self.child_monitor else {
            return;
        };
        if client.write_pod(&0).log().is_err() {
            return;
        }
        let mut stdio = [None, None, None];
        for fd in &mut stdio {
            let Ok(received) = client.recv_fd().log() else {
                return;
            };
            *fd = received;
        }
        if client.set_nonblocking(true).log().is_err() {
            return;
        }

        let mode = info.cfg.mnt_ns;
        monitor.spawn(client, move |client| {
            let child = unsafe { libc::fork() };
            if child == 0 {
                exit_on_error(true);
                let fds = stdio.map(|fd| fd.map_or(-1, IntoRawFd::into_raw_fd));
                exec_root_shell(
                    client.as_raw_fd(),
                    &fds,
                    cred.pid.unwrap_or(-1),
                    &mut req,
                    mode,
                );
                unsafe { libc::_exit(1) };
            }
            if child < 0 {
                error!("su: fork failed, abort");
                return -1;
            }
            child
        });
    }

    fn get_su_info(&self, uid: i32) -> Arc<SuInfo> {
        if uid == AID_ROOT {
            return Arc::new(SuInfo::allow(AID_ROOT));
        }

        let cached = self.cached_su_info.load();
        if cached.uid == uid && cached.is_fresh() {
            let info = Arc::new(cached.refresh());
            self.cached_su_info.store(info.clone());
            return info;
        }

        let info = self.build_su_info(uid);
        self.cached_su_info.store(info.clone());
        info
    }

    #[cfg(feature = "su-check-db")]
    fn build_su_info(&self, uid: i32) -> Arc<SuInfo> {
        let result = || -> LoggedResult<Arc<SuInfo>> {
            let cfg = self.get_db_settings()?;

            // Check multiuser settings
            let mut eval_uid = match cfg.multiuser_mode {
                MultiuserMode::OwnerOnly => {
                    if to_user_id(uid) != 0 {
                        return Ok(Arc::new(SuInfo::deny(uid)));
                    }
                    uid
                }
                MultiuserMode::OwnerManaged => to_app_id(uid),
                _ => uid,
            };
            if to_app_id(eval_uid) < AID_APP_START {
                eval_uid = to_app_id(eval_uid);
            }

            let mut settings = RootSettings::default();
            self.get_root_settings(eval_uid, &mut settings)?;

            let mut mgr_uid = self.get_manager_uid(to_user_id(eval_uid));
            if mgr_uid < 0 && to_app_id(eval_uid) < AID_APP_START {
                for user in self.get_users() {
                    mgr_uid = self.get_manager_uid(user);
                    if mgr_uid >= 0 {
                        break;
                    }
                }
            }

            if mgr_uid < 0 {
                settings.log = false;
                settings.notify = false;
            } else if to_app_id(uid) == to_app_id(mgr_uid) {
                // If it's the manager, allow it silently
                return Ok(Arc::new(SuInfo::allow(uid)));
            }

            // Finally, the SuInfo
            Ok(Arc::new(SuInfo {
                uid,
                eval_uid,
                settings,
                cfg,
                timestamp: Instant::now(),
            }))
        }();

        result.unwrap_or(Arc::new(SuInfo::deny(uid)))
    }

    #[cfg(not(feature = "su-check-db"))]
    fn build_su_info(&self, uid: i32) -> Arc<SuInfo> {
        Arc::new(SuInfo::allow(uid))
    }
}
