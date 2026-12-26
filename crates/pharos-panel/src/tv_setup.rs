// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

//! One-click setup for Android TVs: stop the "OK?" prompt on every controller
//! plug-in.
//!
//! Phones have an "always" checkbox in that dialog, Android TVs don't. The choice
//! can still be stored over adb, by a small program that ships inside Trireme
//! (`UsbAlwaysOpen.java`), so this machine needs nothing but `adb` itself. When
//! that is missing, [`install_plan`] offers the OS's own package.
//!
//! Everything slow runs on a worker thread; the Controllers tab only reads
//! [`phase`].

use std::io::Read;
use std::net::{IpAddr, Ipv6Addr, SocketAddr};
use std::path::PathBuf;
use std::process::{Command, Stdio};
use std::sync::Mutex;
use std::time::{Duration, Instant};

/// Release build first, then the debug build that installs next to it.
const PACKAGES: [&str; 2] = [
    "io.github.cursednumber.trireme",
    "io.github.cursednumber.trireme.debug",
];
const HELPER: &str = "io.github.cursednumber.trireme.UsbAlwaysOpen";
const ADB_PORT: u16 = 5555;
/// How long the user gets to find the remote and accept this computer on the TV.
const ALLOW_WAIT: Duration = Duration::from_secs(60);
/// The controllers Trireme can open by itself. The TV ignores the choice for others.
const DEVICE_FILTER: &str =
    include_str!("../../../client/androidApp/src/main/res/xml/device_filter.xml");

/// Where Google documents and offers adb, for systems we can't install it on.
pub const ADB_DOWNLOAD_PAGE: &str = "https://developer.android.com/tools/releases/platform-tools";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Action {
    Set,
    Clear,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub enum Phase {
    #[default]
    Idle,
    Installing,
    Connecting,
    /// The TV is showing "Allow debugging?" for this computer.
    WaitingForAllow,
    Applying,
    /// Names of the controllers that now open without a prompt.
    Set(Vec<String>),
    Cleared,
    Failed(Failure),
}

impl Phase {
    pub fn busy(&self) -> bool {
        matches!(
            self,
            Phase::Installing | Phase::Connecting | Phase::WaitingForAllow | Phase::Applying
        )
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Failure {
    /// Nothing answers on the adb port: debugging is off on the TV.
    Unreachable,
    /// The TV answered, but nobody accepted this computer in time.
    NotAllowed,
    /// None of Trireme's controllers is plugged into the TV.
    NoController,
    /// Installing adb failed or was cancelled; carries the installer's words.
    Install(String),
    Other(String),
}

struct Shared {
    phase: Phase,
    adb: Option<PathBuf>,
    adb_checked: Option<Instant>,
}

static SHARED: Mutex<Shared> = Mutex::new(Shared {
    phase: Phase::Idle,
    adb: None,
    adb_checked: None,
});

fn shared() -> std::sync::MutexGuard<'static, Shared> {
    SHARED.lock().unwrap_or_else(|e| e.into_inner())
}

pub fn phase() -> Phase {
    shared().phase.clone()
}

/// Is adb on this machine? Looked up at most every few seconds, since the UI asks
/// on every frame.
pub fn adb_available() -> bool {
    let mut s = shared();
    if s.adb_checked
        .is_none_or(|t| t.elapsed() > Duration::from_secs(3))
    {
        s.adb = find_adb();
        s.adb_checked = Some(Instant::now());
    }
    s.adb.is_some()
}

/// The connected Android TV this panel could reach over adb, if there is one.
pub fn connected_tv(status: &control_ipc::HostStatus) -> Option<IpAddr> {
    status
        .clients
        .iter()
        .filter(|c| c.connected && c.android_tv)
        .find_map(|c| {
            let addr: SocketAddr = c.addr.as_deref()?.parse().ok()?;
            let ip = addr.ip().to_canonical();
            is_local(ip).then_some(ip)
        })
}

/// adb is only for the home network: never offer to dial a TV over the internet.
fn is_local(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => v4.is_private() || v4.is_link_local(),
        // fc00::/7. Link-local v6 would need a scope id adb has no use for.
        IpAddr::V6(v6) => v6.segments()[0] & 0xfe00 == 0xfc00 && v6 != Ipv6Addr::UNSPECIFIED,
    }
}

// ---------------------------------------------------------------------------
// Installing adb
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InstallPlan {
    program: &'static str,
    args: Vec<&'static str>,
}

impl InstallPlan {
    /// The exact command, shown to the user before they run it.
    pub fn command_line(&self) -> String {
        format!("{} {}", self.program, self.args.join(" "))
    }
}

/// How to install adb from this OS's own packages (about 10 MB, and the OS keeps it
/// updated). `None` = no safe automatic way; point at [`ADB_DOWNLOAD_PAGE`].
pub fn install_plan() -> Option<InstallPlan> {
    static PLAN: std::sync::OnceLock<Option<InstallPlan>> = std::sync::OnceLock::new();
    PLAN.get_or_init(|| {
        // Image-based systems (Bazzite, Silverblue) don't take packages this way.
        let image_based = std::path::Path::new("/run/ostree-booted").exists();
        plan_for(std::env::consts::OS, image_based, &|tool| {
            find_in_path(tool).is_some()
        })
    })
    .clone()
}

fn plan_for(os: &str, image_based: bool, has: &dyn Fn(&str) -> bool) -> Option<InstallPlan> {
    if os == "windows" {
        return has("winget").then(|| InstallPlan {
            program: "winget",
            args: vec!["install", "--exact", "--id", "Google.PlatformTools"],
        });
    }
    // pkexec is what shows the desktop's own password dialog.
    if os != "linux" || image_based || !has("pkexec") {
        return None;
    }
    let managers: [(&str, &[&'static str]); 4] = [
        (
            "pacman",
            &["pacman", "-S", "--needed", "--noconfirm", "android-tools"],
        ),
        ("apt-get", &["apt-get", "install", "-y", "adb"]),
        ("dnf", &["dnf", "install", "-y", "android-tools"]),
        (
            "zypper",
            &["zypper", "--non-interactive", "install", "android-tools"],
        ),
    ];
    managers
        .iter()
        .find(|(tool, _)| has(tool))
        .map(|(_, args)| InstallPlan {
            program: "pkexec",
            args: args.to_vec(),
        })
}

pub fn install_adb(ctx: &egui::Context) {
    let Some(plan) = install_plan() else { return };
    spawn(ctx, Phase::Installing, move |_| {
        let mut cmd = Command::new(plan.program);
        cmd.args(&plan.args);
        // winget asks its own questions (Google's licence), so it gets a visible
        // console; elsewhere the output is kept to explain a failure.
        #[cfg(windows)]
        let result = {
            use std::os::windows::process::CommandExt;
            const CREATE_NEW_CONSOLE: u32 = 0x0000_0010;
            cmd.creation_flags(CREATE_NEW_CONSOLE)
                .status()
                .map(|s| (s.success(), String::new()))
        };
        #[cfg(not(windows))]
        let result = cmd.stdin(Stdio::null()).output().map(|o| {
            let err = String::from_utf8_lossy(&o.stderr).into_owned();
            (o.status.success(), err)
        });

        let adb = find_adb();
        let mut s = shared();
        s.adb_checked = Some(Instant::now());
        s.adb = adb;
        let found = s.adb.is_some();
        drop(s);
        match result {
            _ if found => Phase::Idle,
            Ok((_, err)) => Phase::Failed(Failure::Install(last_line(&err))),
            Err(e) => Phase::Failed(Failure::Install(e.to_string())),
        }
    });
}

fn find_adb() -> Option<PathBuf> {
    find_in_path("adb").or_else(|| {
        let mut dirs: Vec<PathBuf> = ["ANDROID_HOME", "ANDROID_SDK_ROOT"]
            .iter()
            .filter_map(std::env::var_os)
            .map(|d| PathBuf::from(d).join("platform-tools"))
            .collect();
        if cfg!(windows) {
            if let Some(local) = dirs::data_local_dir() {
                // winget's folder joins PATH only for programs started afterwards.
                dirs.push(local.join("Microsoft").join("WinGet").join("Links"));
                dirs.push(local.join("Android").join("Sdk").join("platform-tools"));
            }
        } else {
            if let Some(home) = dirs::home_dir() {
                dirs.push(home.join("Android/Sdk/platform-tools"));
            }
            dirs.push(PathBuf::from("/opt/android-sdk/platform-tools"));
        }
        find_in(dirs, "adb")
    })
}

fn find_in_path(tool: &str) -> Option<PathBuf> {
    find_in(std::env::split_paths(&std::env::var_os("PATH")?), tool)
}

fn find_in(dirs: impl IntoIterator<Item = PathBuf>, tool: &str) -> Option<PathBuf> {
    let file = format!("{tool}{}", std::env::consts::EXE_SUFFIX);
    dirs.into_iter()
        // A relative PATH entry would run whatever sits in the current folder.
        .filter(|d| d.is_absolute())
        .map(|d| d.join(&file))
        .find(|p| p.is_file())
}

// ---------------------------------------------------------------------------
// Talking to the TV
// ---------------------------------------------------------------------------

pub fn run(ctx: &egui::Context, tv: IpAddr, action: Action) {
    let Some(adb) = shared().adb.clone() else {
        return;
    };
    spawn(ctx, Phase::Connecting, move |progress| {
        apply(&Adb::new(adb, tv), action, progress).unwrap_or_else(Phase::Failed)
    });
}

/// Run `work` on a thread, publishing its phases. One job at a time.
fn spawn(
    ctx: &egui::Context,
    first: Phase,
    work: impl FnOnce(&dyn Fn(Phase)) -> Phase + Send + 'static,
) {
    {
        let mut s = shared();
        if s.phase.busy() {
            return;
        }
        s.phase = first;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let publish = |p: Phase| {
            shared().phase = p;
            ctx.request_repaint();
        };
        let last = work(&publish);
        publish(last);
    });
}

struct Adb {
    program: PathBuf,
    target: String,
}

impl Adb {
    fn new(program: PathBuf, tv: IpAddr) -> Self {
        Self {
            program,
            target: SocketAddr::new(tv, ADB_PORT).to_string(),
        }
    }

    fn command(&self, args: &[&str]) -> Command {
        let mut cmd = Command::new(&self.program);
        cmd.args(args).stdin(Stdio::null());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            const CREATE_NO_WINDOW: u32 = 0x0800_0000;
            cmd.creation_flags(CREATE_NO_WINDOW);
        }
        cmd
    }

    fn call(&self, args: &[&str], timeout: Duration) -> Result<Output, Failure> {
        run_bounded(self.command(args), timeout)
    }

    fn shell(&self, script: &str) -> Result<Output, Failure> {
        self.call(
            &["-s", &self.target, "shell", script],
            Duration::from_secs(20),
        )
    }
}

fn apply(adb: &Adb, action: Action, progress: &dyn Fn(Phase)) -> Result<Phase, Failure> {
    // Started on its own with no pipes: adb's background server would otherwise
    // inherit ours and keep them open.
    let _ = adb
        .command(&["start-server"])
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status();

    let hello = adb.call(&["connect", &adb.target], Duration::from_secs(15))?;
    let ours = !hello.text().contains("already connected");
    let result = (|| {
        wait_until_allowed(adb, &hello.text(), progress)?;
        progress(Phase::Applying);
        use_helper(adb, action)
    })();
    if ours {
        let _ = adb.call(&["disconnect", &adb.target], Duration::from_secs(5));
    }
    result
}

fn wait_until_allowed(adb: &Adb, hello: &str, progress: &dyn Fn(Phase)) -> Result<(), Failure> {
    let deadline = Instant::now() + ALLOW_WAIT;
    loop {
        let state = adb.call(&["-s", &adb.target, "get-state"], Duration::from_secs(5))?;
        match link(hello, &state.text()) {
            Link::Ready => return Ok(()),
            Link::Unreachable => return Err(Failure::Unreachable),
            Link::NeedsAllow => progress(Phase::WaitingForAllow),
        }
        if Instant::now() > deadline {
            return Err(Failure::NotAllowed);
        }
        std::thread::sleep(Duration::from_secs(1));
    }
}

#[derive(Debug, PartialEq, Eq)]
enum Link {
    Ready,
    NeedsAllow,
    Unreachable,
}

/// Read adb's answers to `connect` and `get-state`. adb reports most failures as
/// text with a success exit code.
fn link(hello: &str, state: &str) -> Link {
    if state.lines().any(|l| l.trim() == "device") {
        Link::Ready
    } else if state.contains("unauthorized")
        || state.contains("offline")
        || hello.contains("failed to authenticate")
    {
        Link::NeedsAllow
    } else {
        Link::Unreachable
    }
}

fn use_helper(adb: &Adb, action: Action) -> Result<Phase, Failure> {
    let (package, apk) = PACKAGES
        .iter()
        .find_map(|p| {
            let out = adb.shell(&format!("pm path {p}")).ok()?;
            Some((*p, apk_path(&out.stdout)?))
        })
        .ok_or_else(|| Failure::Other("Trireme was not found on the TV".into()))?;
    let verb = match action {
        Action::Set => "set",
        Action::Clear => "clear",
    };
    let ids = known_controllers().join(" ");
    let out = adb.shell(&format!(
        "CLASSPATH='{apk}' app_process / {HELPER} {verb} {package} {ids}"
    ))?;
    let (devices, chosen) =
        parse_report(&out.stdout).ok_or_else(|| Failure::Other(last_line(&out.text())))?;
    match action {
        Action::Clear if !chosen => Ok(Phase::Cleared),
        Action::Set if devices.is_empty() => Err(Failure::NoController),
        Action::Set if chosen => Ok(Phase::Set(devices)),
        _ => Err(Failure::Other(last_line(&out.text()))),
    }
}

/// First APK of a `pm path` answer. It goes into a shell command on the TV, so
/// anything but a plain path is refused.
fn apk_path(out: &str) -> Option<String> {
    let path = out
        .lines()
        .find_map(|l| l.trim().strip_prefix("package:"))?;
    let plain = |c: char| c.is_ascii_alphanumeric() || "/._-=~+".contains(c);
    (path.starts_with('/') && path.chars().all(plain)).then(|| path.to_string())
}

/// The helper's report: controller names, and whether a choice is stored. `None`
/// when it never got as far as reporting.
fn parse_report(out: &str) -> Option<(Vec<String>, bool)> {
    let mut devices = Vec::new();
    let mut chosen = None;
    for line in out.lines() {
        let mut f = line.trim_end().splitn(3, '\t');
        match (f.next(), f.next(), f.next()) {
            (Some("device"), Some(id), name) => devices.push(match name {
                Some(n) if !n.is_empty() && n != "null" => n.to_string(),
                _ => id.to_string(),
            }),
            (Some("choice"), Some(v), _) => chosen = Some(v == "true"),
            _ => {}
        }
    }
    chosen.map(|c| (devices, c))
}

/// `vid:pid` (hex) of every controller in Trireme's device filter, which has them
/// in decimal.
fn known_controllers() -> Vec<String> {
    let number = |tag: &str, name: &str| -> Option<u16> {
        let rest = tag.split_once(&format!("{name}=\""))?.1;
        rest.split_once('"')?.0.parse().ok()
    };
    DEVICE_FILTER
        .split("<usb-device ")
        .skip(1)
        .filter_map(|tag| {
            let (v, p) = (number(tag, "vendor-id")?, number(tag, "product-id")?);
            Some(format!("{v:04x}:{p:04x}"))
        })
        .collect()
}

// ---------------------------------------------------------------------------
// Running a program with a time limit
// ---------------------------------------------------------------------------

struct Output {
    stdout: String,
    stderr: String,
}

impl Output {
    fn text(&self) -> String {
        format!("{}\n{}", self.stdout, self.stderr)
    }
}

fn run_bounded(mut cmd: Command, timeout: Duration) -> Result<Output, Failure> {
    let other = |e: std::io::Error| Failure::Other(e.to_string());
    let mut child = cmd
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(other)?;
    let deadline = Instant::now() + timeout;
    // Every answer here is a few lines, so it fits the pipes until we read it.
    while child.try_wait().map_err(other)?.is_none() {
        if Instant::now() > deadline {
            let _ = child.kill();
            let _ = child.wait();
            return Err(Failure::Unreachable);
        }
        std::thread::sleep(Duration::from_millis(50));
    }
    let read = |pipe: Option<&mut dyn Read>| {
        let mut buf = Vec::new();
        if let Some(p) = pipe {
            let _ = p.read_to_end(&mut buf);
        }
        String::from_utf8_lossy(&buf).into_owned()
    };
    Ok(Output {
        stdout: read(child.stdout.as_mut().map(|p| p as &mut dyn Read)),
        stderr: read(child.stderr.as_mut().map(|p| p as &mut dyn Read)),
    })
}

fn last_line(text: &str) -> String {
    let line = text.lines().rev().find(|l| !l.trim().is_empty());
    line.unwrap_or("").trim().chars().take(200).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn known_controllers_come_from_triremes_list() {
        let ids = known_controllers();
        assert!(ids.contains(&"37d7:2401".to_string()), "{ids:?}");
        assert!(ids.contains(&"045e:028e".to_string()), "{ids:?}");
        // The comment above the list must not add entries of its own.
        assert_eq!(
            ids.len(),
            DEVICE_FILTER.matches("<usb-device vendor-id").count()
        );
    }

    #[test]
    fn only_a_connected_tv_on_the_home_network_counts() {
        let tv = |addr: &str, connected: bool, android_tv: bool| {
            let status: control_ipc::HostStatus = serde_json::from_value(serde_json::json!({
                "hostname": "h", "streaming": true, "outputs": [], "media": null,
                "clients": [{
                    "addr": addr, "pubkey": null, "connected": connected,
                    "encoder": "", "codec": "", "fps": 0, "frames_sent": 0,
                    "android_tv": android_tv,
                }],
            }))
            .unwrap();
            connected_tv(&status).map(|ip| ip.to_string())
        };
        let home = Some("192.168.1.9".to_string());
        assert_eq!(tv("192.168.1.9:51234", true, true), home);
        assert_eq!(tv("[::ffff:192.168.1.9]:51234", true, true), home);
        assert_eq!(tv("192.168.1.9:51234", true, false), None);
        assert_eq!(tv("192.168.1.9:51234", false, true), None);
        assert_eq!(tv("203.0.113.7:51234", true, true), None);
    }

    #[test]
    fn install_plan_uses_the_systems_own_packages() {
        let plan = |os: &str, image: bool, tools: &[&str]| {
            plan_for(os, image, &|t| tools.contains(&t)).map(|p| p.command_line())
        };
        let cmd = |s: &str| Some(s.to_string());
        assert_eq!(
            plan("linux", false, &["pkexec", "pacman"]),
            cmd("pkexec pacman -S --needed --noconfirm android-tools")
        );
        assert_eq!(
            plan("linux", false, &["pkexec", "apt-get"]),
            cmd("pkexec apt-get install -y adb")
        );
        assert_eq!(
            plan("windows", false, &["winget"]),
            cmd("winget install --exact --id Google.PlatformTools")
        );
        assert_eq!(plan("linux", true, &["pkexec", "dnf"]), None);
        assert_eq!(plan("linux", false, &["pacman"]), None);
        assert_eq!(plan("windows", false, &[]), None);
        assert_eq!(plan("macos", false, &["pkexec"]), None);
    }

    #[test]
    fn reads_adbs_answers() {
        assert_eq!(link("connected to x", "device\n"), Link::Ready);
        assert_eq!(
            link("failed to authenticate to x", "error: device unauthorized."),
            Link::NeedsAllow
        );
        assert_eq!(
            link("connected to x", "error: device offline"),
            Link::NeedsAllow
        );
        assert_eq!(
            link(
                "failed to connect to 'x': Connection refused",
                "error: device 'x' not found"
            ),
            Link::Unreachable
        );
    }

    #[test]
    fn reads_the_helpers_report() {
        let out =
            "device\t37d7:2401\tFlydigi Vader 5 Pro\r\ndevice\t045e:028e\tnull\nchoice\ttrue\n";
        let names = vec!["Flydigi Vader 5 Pro".to_string(), "045e:028e".to_string()];
        assert_eq!(parse_report(out), Some((names, true)));
        assert_eq!(parse_report("choice\tfalse"), Some((vec![], false)));
        assert_eq!(parse_report("Error: Could not find class"), None);
    }

    #[test]
    fn refuses_an_apk_path_that_is_not_plain() {
        assert_eq!(
            apk_path("package:/data/app/~~aB3==/io.x-1_Q==/base.apk\n").as_deref(),
            Some("/data/app/~~aB3==/io.x-1_Q==/base.apk")
        );
        assert_eq!(apk_path("package:/data/a';reboot;'.apk"), None);
        assert_eq!(apk_path(""), None);
    }

    #[cfg(unix)]
    #[test]
    fn a_hung_program_is_stopped() {
        let mut cmd = Command::new("sleep");
        cmd.arg("30");
        let start = Instant::now();
        assert!(run_bounded(cmd, Duration::from_millis(200)).is_err());
        assert!(start.elapsed() < Duration::from_secs(5));
    }
}
