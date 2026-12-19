// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

//! Audio for Pharos (BATTLE_PLAN §7): capture a PipeWire sink monitor
//! (Linux) / WASAPI loopback (Windows, M3) → **Opus**, low-latency, in the
//! shared core from M2 so host (encode) and desktop client (decode) use one
//! implementation.
//!
//! This slice provides the codec + Linux capture. Transport (an audio stream
//! alongside video) and client playback are the next slice. Android decodes
//! Opus via `MediaCodec`, so the libopus binding here is host/desktop-side:
//! it's compiled for both Linux and Windows, and the Windows host's WASAPI
//! Opus capture path is already in place.

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AudioBackend {
    Pipewire,
    Wasapi,
}

pub fn default_backend() -> AudioBackend {
    if cfg!(windows) {
        AudioBackend::Wasapi
    } else {
        AudioBackend::Pipewire
    }
}

/// Opus is locked to 48 kHz stereo with 20 ms frames (960 samples/channel) —
/// the low-latency sweet spot and a valid Opus frame size. Both ends agree on
/// these so a packet is self-describing by position.
pub const SAMPLE_RATE: u32 = 48_000;
pub const CHANNELS: usize = 2;
/// Samples *per channel* in one 20 ms frame.
pub const FRAME_SAMPLES: usize = 960;
/// Interleaved i16 samples in one frame (both channels).
pub const FRAME_INTERLEAVED: usize = FRAME_SAMPLES * CHANNELS;
/// Default target bitrate — transparent enough for desktop + game audio.
pub const DEFAULT_BITRATE: i32 = 96_000;

#[cfg(any(target_os = "linux", target_os = "windows"))]
pub use codec::{OpusDecoder, OpusEncoder};

#[cfg(any(target_os = "linux", target_os = "windows"))]
mod codec {
    use super::{CHANNELS, FRAME_INTERLEAVED, SAMPLE_RATE};
    use anyhow::{anyhow, Result};

    /// Opus encoder fixed to our 48 kHz / stereo / low-delay profile.
    pub struct OpusEncoder {
        enc: opus::Encoder,
    }

    impl OpusEncoder {
        pub fn new(bitrate: i32) -> Result<Self> {
            let mut enc = opus::Encoder::new(
                SAMPLE_RATE,
                opus::Channels::Stereo,
                opus::Application::LowDelay,
            )
            .map_err(|e| anyhow!("opus encoder: {e}"))?;
            enc.set_bitrate(opus::Bitrate::Bits(bitrate))
                .map_err(|e| anyhow!("opus bitrate: {e}"))?;
            Ok(Self { enc })
        }

        /// Encode one 20 ms frame (`FRAME_INTERLEAVED` interleaved i16) into an
        /// Opus packet.
        pub fn encode_frame(&mut self, pcm: &[i16]) -> Result<Vec<u8>> {
            anyhow::ensure!(
                pcm.len() == FRAME_INTERLEAVED,
                "frame must be {FRAME_INTERLEAVED} interleaved i16, got {}",
                pcm.len()
            );
            // 4000 is comfortably above any single 20 ms stereo packet.
            self.enc
                .encode_vec(pcm, 4000)
                .map_err(|e| anyhow!("opus encode: {e}"))
        }
    }

    /// Opus decoder, the mirror of [`OpusEncoder`].
    pub struct OpusDecoder {
        dec: opus::Decoder,
    }

    impl OpusDecoder {
        pub fn new() -> Result<Self> {
            let dec = opus::Decoder::new(SAMPLE_RATE, opus::Channels::Stereo)
                .map_err(|e| anyhow!("opus decoder: {e}"))?;
            Ok(Self { dec })
        }

        /// Decode one Opus packet into interleaved i16 (one frame).
        pub fn decode_frame(&mut self, packet: &[u8]) -> Result<Vec<i16>> {
            let mut out = vec![0i16; FRAME_INTERLEAVED];
            let per_ch = self
                .dec
                .decode(packet, &mut out, false)
                .map_err(|e| anyhow!("opus decode: {e}"))?;
            out.truncate(per_ch * CHANNELS);
            Ok(out)
        }
    }
}

// ---- Linux capture: a PipeWire sink monitor via `parec` (raw s16le) --------

/// The default sink's monitor source — capturing it gives us the system mix
/// (everything playing on the host), the desktop/game audio we want to stream.
#[cfg(target_os = "linux")]
pub fn default_monitor() -> anyhow::Result<String> {
    use anyhow::Context;
    let out = std::process::Command::new("pactl")
        .arg("get-default-sink")
        .output()
        .context("run `pactl get-default-sink` (is PipeWire/Pulse running?)")?;
    anyhow::ensure!(out.status.success(), "pactl get-default-sink failed");
    let sink = String::from_utf8_lossy(&out.stdout).trim().to_string();
    anyhow::ensure!(!sink.is_empty(), "no default sink");
    Ok(format!("{sink}.monitor"))
}

/// A per-session PipeWire **null sink**. Apps launched into the virtual display
/// are routed here (via `PULSE_SINK`), so the stream captures *their* audio off
/// this sink's monitor — not the host's desktop default sink. That fixes the
/// twin failure of capturing the default monitor: silent game audio (the game
/// was routed elsewhere) and a desktop leak (a YouTube tab on the default sink
/// reaching the stream). It also keeps a couch game off the host's speakers.
///
/// RAII: the module is unloaded on drop, so the session's sink disappears when
/// streaming ends.
#[cfg(target_os = "linux")]
pub struct NullSink {
    module_id: String,
    sink_name: String,
}

#[cfg(target_os = "linux")]
impl NullSink {
    /// Load `module-null-sink` named `name`, returning a guard that unloads it on
    /// drop. Any stale module of the same `sink_name` (left by a crashed prior
    /// run) is unloaded first so the name is free to reuse.
    pub fn create(name: &str) -> anyhow::Result<Self> {
        use anyhow::Context;
        unload_existing_null_sink(name);
        let out = std::process::Command::new("pactl")
            .args([
                "load-module",
                "module-null-sink",
                &format!("sink_name={name}"),
                "sink_properties=device.description=Pharos-Stream",
            ])
            .output()
            .context("run `pactl load-module module-null-sink` (PipeWire/Pulse running?)")?;
        anyhow::ensure!(
            out.status.success(),
            "pactl load-module module-null-sink failed: {}",
            String::from_utf8_lossy(&out.stderr).trim()
        );
        let module_id = String::from_utf8_lossy(&out.stdout).trim().to_string();
        anyhow::ensure!(!module_id.is_empty(), "pactl returned an empty module id");
        Ok(Self {
            module_id,
            sink_name: name.to_string(),
        })
    }

    /// The sink name apps should target via `PULSE_SINK`.
    pub fn sink_name(&self) -> &str {
        &self.sink_name
    }

    /// The monitor source to capture (what this sink is "playing").
    pub fn monitor(&self) -> String {
        format!("{}.monitor", self.sink_name)
    }
}

#[cfg(target_os = "linux")]
impl Drop for NullSink {
    fn drop(&mut self) {
        let _ = std::process::Command::new("pactl")
            .args(["unload-module", &self.module_id])
            .output();
    }
}

/// Best-effort: unload any existing `module-null-sink` whose argument names
/// `sink_name=<name>` — a stale sink from a crashed run would block re-creating
/// it under the same name.
#[cfg(target_os = "linux")]
fn unload_existing_null_sink(name: &str) {
    let Ok(out) = std::process::Command::new("pactl")
        .args(["list", "short", "modules"])
        .output()
    else {
        return;
    };
    let needle = format!("sink_name={name}");
    for line in String::from_utf8_lossy(&out.stdout).lines() {
        // `<id>\tmodule-null-sink\t<args>`
        let mut cols = line.split('\t');
        let (Some(id), Some(module), Some(args)) = (cols.next(), cols.next(), cols.next()) else {
            continue;
        };
        if module == "module-null-sink" && args.contains(&needle) {
            let _ = std::process::Command::new("pactl")
                .args(["unload-module", id])
                .output();
        }
    }
}

/// Feeds the real desktop's sound into the stream while the client mirrors the
/// real desktop. Links the default sink's monitor ports straight into the session
/// sink, so the PC keeps playing as normal and there is nothing to restore after.
/// PipeWire drops the links itself if either sink goes away.
#[cfg(target_os = "linux")]
#[derive(Default)]
pub struct DesktopAudio {
    /// The sink being streamed, and its `(output, input)` port links.
    linked: Option<(String, Vec<(String, String)>)>,
}

#[cfg(target_os = "linux")]
impl DesktopAudio {
    /// One idempotent pass; the caller loops it. Follows default-sink changes and
    /// re-links a sink that came back (e.g. Bluetooth headphones).
    pub fn reconcile(&mut self, want: bool, stream_sink: &str) {
        let source = if want {
            default_monitor()
                .ok()
                .and_then(|m| m.strip_suffix(".monitor").map(str::to_string))
                // Never loop the stream sink into itself.
                .filter(|s| s != stream_sink)
        } else {
            None
        };
        self.follow(source.as_deref(), stream_sink);
    }

    fn follow(&mut self, source: Option<&str>, stream_sink: &str) {
        let current = self.linked.as_ref().map(|(s, _)| s.as_str());
        let changed = current != source;
        if changed {
            if let Some((old, links)) = self.linked.take() {
                for (from, to) in &links {
                    let _ = pw_link(&["-d", from, to]);
                }
                tracing::info!("desktop audio: stopped streaming '{old}'");
            }
        }
        let Some(source) = source else { return };
        let links = match pw_link(&["-o"]) {
            Ok(ports) => monitor_links(&ports, source, stream_sink),
            Err(e) => {
                tracing::debug!("desktop audio: list ports: {e:#}");
                return;
            }
        };
        // Relinking an existing link fails with "File exists", which is fine.
        let mut ok = !links.is_empty();
        for (from, to) in &links {
            if let Err(e) = pw_link(&[from, to]) {
                if !format!("{e:#}").contains("File exists") {
                    tracing::debug!("desktop audio: link {from} -> {to}: {e:#}");
                    ok = false;
                }
            }
        }
        if changed && ok {
            tracing::info!("desktop audio: streaming '{source}' while mirroring");
        } else if changed {
            tracing::warn!("desktop audio: couldn't link '{source}' into the stream");
        }
        self.linked = Some((source.to_string(), links));
    }
}

/// Run `pw-link`, returning stdout, or its stderr as the error.
#[cfg(target_os = "linux")]
fn pw_link(args: &[&str]) -> anyhow::Result<String> {
    use anyhow::Context;
    let out = std::process::Command::new("pw-link")
        .env("LC_ALL", "C") // callers match on the error text
        .args(args)
        .output()
        .context("run `pw-link`")?;
    anyhow::ensure!(
        out.status.success(),
        "{}",
        String::from_utf8_lossy(&out.stderr).trim()
    );
    Ok(String::from_utf8_lossy(&out.stdout).into_owned())
}

/// Map `source`'s monitor ports onto the stereo stream sink: left-side channels to
/// FL, right-side to FR, and centre/LFE/mono to both (so 5.1 dialogue isn't lost).
#[cfg(target_os = "linux")]
fn monitor_links(ports: &str, source: &str, stream_sink: &str) -> Vec<(String, String)> {
    let prefix = format!("{source}:monitor_");
    let mut links = Vec::new();
    for port in ports.lines().map(str::trim) {
        let Some(ch) = port.strip_prefix(&prefix) else {
            continue;
        };
        let sides: &[&str] = match ch {
            "FL" | "RL" | "SL" | "AUX0" => &["FL"],
            "FR" | "RR" | "SR" | "AUX1" => &["FR"],
            "FC" | "LFE" | "MONO" => &["FL", "FR"],
            _ => &[],
        };
        for side in sides {
            links.push((port.to_string(), format!("{stream_sink}:playback_{side}")));
        }
    }
    links
}

/// Move every sink-input that belongs to a streamed app onto `sink`. An app
/// counts as streamed when its process environment has either
/// `WAYLAND_DISPLAY=<socket>` (it renders into the virtual display) or
/// `PULSE_SINK=<sink>` (it was launched for the stream, including games started
/// from Steam's gamescope Big Picture session, which render on gamescope's own
/// display). This catches game audio that bypassed `PULSE_SINK`: Steam titles
/// spawned by an already-running Steam, and apps that talk to PipeWire natively
/// (SDL's PipeWire backend), which ignores `PULSE_SINK` and may also be pinned
/// to the desktop output by WirePlumber's remembered per-app target.
///
/// The owning pid is read from the sink-input itself when present, else from
/// its client: native PipeWire streams carry `application.process.id` only on
/// the client object. Best-effort and idempotent: inputs already on `sink` are
/// skipped. One pass; the caller loops it.
#[cfg(target_os = "linux")]
pub fn reconcile_virtual_display_audio(socket: &str, sink: &str) {
    let pactl = |args: &[&str]| {
        std::process::Command::new("pactl")
            .args(args)
            .output()
            .ok()
            .map(|o| String::from_utf8_lossy(&o.stdout).into_owned())
    };
    let Some(inputs) = pactl(&["list", "sink-inputs"]) else {
        return;
    };
    let inputs = parse_sink_inputs(&inputs);
    if inputs.is_empty() {
        return;
    }
    let sink_index = pactl(&["list", "short", "sinks"]).and_then(|t| sink_index_by_name(&t, sink));
    // Only ask for clients when some input lacks its own pid.
    let clients = if inputs.iter().any(|i| i.pid.is_none()) {
        pactl(&["list", "clients"])
            .map(|t| parse_client_pids(&t))
            .unwrap_or_default()
    } else {
        Default::default()
    };
    for input in &inputs {
        if sink_index.is_some() && input.sink == sink_index {
            continue;
        }
        let pid = input
            .pid
            .clone()
            .or_else(|| input.client.as_ref().and_then(|c| clients.get(c).cloned()));
        let Some(pid) = pid else { continue };
        let Ok(environ) = std::fs::read(format!("/proc/{pid}/environ")) else {
            continue;
        };
        if environ_is_streamed(&environ, socket, sink) {
            let _ = std::process::Command::new("pactl")
                .args(["move-sink-input", &input.id, sink])
                .output();
        }
    }
}

/// One `pactl list sink-inputs` entry, reduced to what the reconciler needs.
#[cfg(target_os = "linux")]
#[derive(Debug, PartialEq)]
struct SinkInput {
    id: String,
    /// Index of the sink it plays on (`Sink: 52`).
    sink: Option<String>,
    /// Index of its client (`Client: 16368`).
    client: Option<String>,
    /// `application.process.id`, when the input itself carries it.
    pid: Option<String>,
}

#[cfg(target_os = "linux")]
fn parse_sink_inputs(text: &str) -> Vec<SinkInput> {
    text.split("Sink Input #")
        .skip(1)
        .filter_map(|block| {
            let id = block.split_whitespace().next()?.to_string();
            let field = |key: &str| {
                block
                    .lines()
                    .find_map(|l| l.trim().strip_prefix(key))
                    .map(|v| v.trim().trim_matches('"').to_string())
                    .filter(|v| !v.is_empty())
            };
            Some(SinkInput {
                id,
                sink: field("Sink:"),
                client: field("Client:"),
                pid: field("application.process.id = "),
            })
        })
        .collect()
}

/// Client index → `application.process.id`, from `pactl list clients`.
#[cfg(target_os = "linux")]
fn parse_client_pids(text: &str) -> std::collections::HashMap<String, String> {
    text.split("Client #")
        .skip(1)
        .filter_map(|block| {
            let id = block.split_whitespace().next()?.to_string();
            let pid = block
                .lines()
                .find_map(|l| l.trim().strip_prefix("application.process.id = "))
                .map(|v| v.trim().trim_matches('"').to_string())?;
            Some((id, pid))
        })
        .collect()
}

/// The index of sink `name` in `pactl list short sinks` output.
#[cfg(target_os = "linux")]
fn sink_index_by_name(text: &str, name: &str) -> Option<String> {
    text.lines().find_map(|l| {
        let mut cols = l.split('\t');
        let idx = cols.next()?;
        (cols.next()? == name).then(|| idx.to_string())
    })
}

/// Does a NUL-separated `/proc/<pid>/environ` mark the process as streamed:
/// `WAYLAND_DISPLAY=<socket>` or `PULSE_SINK=<sink>`?
#[cfg(target_os = "linux")]
fn environ_is_streamed(environ: &[u8], socket: &str, sink: &str) -> bool {
    let display = format!("WAYLAND_DISPLAY={socket}");
    let pulse = format!("PULSE_SINK={sink}");
    environ
        .split(|&b| b == 0)
        .any(|e| e == display.as_bytes() || e == pulse.as_bytes())
}

/// Capture system audio (a sink monitor) as 20 ms stereo frames, Opus-encode
/// each, and hand the packet to `on_packet`. Blocking; spawns `parec` for raw
/// s16le PCM. Stops after `max_frames` (None = until the stream ends/errors).
/// Returns the number of frames emitted.
///
/// `device` defaults to [`default_monitor`]. The subprocess capture mirrors the
/// video path's ffmpeg pattern; an in-process PipeWire client is a later
/// refinement.
#[cfg(target_os = "linux")]
pub fn capture_opus(
    device: Option<&str>,
    bitrate: i32,
    max_frames: Option<usize>,
    mut on_packet: impl FnMut(Vec<u8>),
) -> anyhow::Result<usize> {
    use anyhow::Context;
    use std::io::Read;

    let device = match device {
        Some(d) => d.to_string(),
        None => default_monitor()?,
    };
    // Capture with `parec`: targeting a sink's `.monitor` source is first-class
    // and reliable — parec binds to EXACTLY the device we name (verified: it lands
    // on `pharos_stream.monitor`, source idx matches).
    //
    // We previously tried `pw-record -P "{ stream.capture.sink=true … }"` to get a
    // prettier "sink capture" tray label, but `stream.capture.sink=true` makes
    // WirePlumber auto-route the capture to the DEFAULT sink's monitor and ignore
    // `--target` — so it silently captured the host's *desktop* (idle ⇒ silence on
    // the wire, plus the leak risk this null-sink design exists to prevent) instead
    // of the session sink. Correct capture beats a nicer label; reverted. The
    // descriptive name rides on `--client-name`/`--stream-name` instead.
    //
    // Output is raw interleaved s16le on stdout — the exact bytes the frame loop reads.
    //
    // `--latency-msec` is ESSENTIAL: without it parec uses PulseAudio's default record
    // buffer, which on pipewire-pulse is ~1.8s — the DOMINANT audio-lag source (measured:
    // beep→stdout 1841ms by default vs 49ms at 30ms). PHAROS_AUDIO_CAPTURE_MS tunes the
    // buffer (default 15ms; measured clean — 5–10ms also captured cleanly idle but leave
    // no headroom under load). `pactl`'s "Buffer Latency: 0" does NOT reflect this
    // fragment buffer — measure end-to-end, don't trust it.
    let cap_ms: u32 = std::env::var("PHAROS_AUDIO_CAPTURE_MS")
        .ok()
        .and_then(|s| s.parse().ok())
        .filter(|&n| n > 0)
        .unwrap_or(15);
    let device_arg = format!("--device={device}");
    let latency_arg = format!("--latency-msec={cap_ms}");
    let mut child = std::process::Command::new("parec")
        .args([
            device_arg.as_str(),
            latency_arg.as_str(),
            "--format=s16le",
            "--rate=48000",
            "--channels=2",
            "--client-name=Pharos audio capture",
            "--stream-name=Pharos stream audio",
        ])
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::null())
        .spawn()
        .context("spawn `parec` (needs pipewire-pulse / pulseaudio)")?;
    let mut stdout = child
        .stdout
        .take()
        .ok_or_else(|| anyhow::anyhow!("parec stdout missing"))?;

    let mut enc = OpusEncoder::new(bitrate)?;
    let mut raw = vec![0u8; FRAME_INTERLEAVED * 2]; // i16 = 2 bytes
    let mut pcm = vec![0i16; FRAME_INTERLEAVED];
    let mut frames = 0usize;

    loop {
        if max_frames.is_some_and(|m| frames >= m) {
            break;
        }
        if stdout.read_exact(&mut raw).is_err() {
            break; // stream ended
        }
        for (i, s) in pcm.iter_mut().enumerate() {
            *s = i16::from_le_bytes([raw[i * 2], raw[i * 2 + 1]]);
        }
        match enc.encode_frame(&pcm) {
            Ok(pkt) => on_packet(pkt),
            Err(e) => {
                let _ = child.kill();
                let _ = child.wait();
                return Err(e);
            }
        }
        frames += 1;
    }

    let _ = child.kill();
    let _ = child.wait();
    Ok(frames)
}

// ---- Windows capture: WASAPI loopback of the default render endpoint ---------

/// Capture the system mix (everything playing on the default output device) via
/// **WASAPI loopback**, resample/convert to 48 kHz stereo i16, Opus-encode each
/// 20 ms frame, and hand the packet to `on_packet`. Blocking; runs on the calling
/// thread (the host spawns one). Stops after `max_frames` (None = until error).
/// `device` is ignored (always the default render endpoint, like the Linux monitor).
///
/// Loopback delivers data only while the endpoint is *active* (something playing);
/// on silence it yields nothing, so the stream naturally pauses and resumes — the
/// client treats a gap as silence. (A silent keep-alive render stream to force
/// continuous delivery is a later refinement.)
#[cfg(target_os = "windows")]
pub fn capture_opus(
    _device: Option<&str>,
    bitrate: i32,
    max_frames: Option<usize>,
    mut on_packet: impl FnMut(Vec<u8>),
) -> anyhow::Result<usize> {
    use std::slice;
    use windows::Win32::Media::Audio::{
        eConsole, eRender, IAudioCaptureClient, IAudioClient, IMMDeviceEnumerator,
        MMDeviceEnumerator, AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK,
    };
    use windows::Win32::System::Com::{
        CoCreateInstance, CoInitializeEx, CoTaskMemFree, CLSCTX_ALL, COINIT_MULTITHREADED,
    };

    // WASAPI's `AUDCLNT_BUFFERFLAGS_SILENT` = 0x2 — the buffer is silence and its
    // memory needn't be read (we synthesize zeros instead).
    const BUFFERFLAGS_SILENT: u32 = 0x2;
    #[inline]
    fn f32_to_i16(s: f32) -> i16 {
        (s.clamp(-1.0, 1.0) * 32767.0) as i16
    }

    unsafe {
        // WinRT/COM apartment on this thread, or interface calls fail.
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);

        let enumerator: IMMDeviceEnumerator =
            CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL)
                .map_err(|e| anyhow::anyhow!("MMDeviceEnumerator: {e}"))?;
        // Default *render* endpoint; loopback captures what it plays — the system mix.
        let device = enumerator
            .GetDefaultAudioEndpoint(eRender, eConsole)
            .map_err(|e| anyhow::anyhow!("GetDefaultAudioEndpoint(render): {e}"))?;
        let client: IAudioClient = device
            .Activate(CLSCTX_ALL, None)
            .map_err(|e| anyhow::anyhow!("Activate IAudioClient: {e}"))?;

        let pwfx = client
            .GetMixFormat()
            .map_err(|e| anyhow::anyhow!("GetMixFormat: {e}"))?;
        let wfx = *pwfx; // copy the WAVEFORMATEX header before Initialize/free
        let rate = wfx.nSamplesPerSec;
        let channels = wfx.nChannels as usize;
        let bits = wfx.wBitsPerSample as usize;
        anyhow::ensure!(channels >= 1, "WASAPI reported 0 channels");
        anyhow::ensure!(
            rate == SAMPLE_RATE,
            "WASAPI mix rate is {rate} Hz; Pharos needs {SAMPLE_RATE} Hz \
             (set the Windows output device sample rate to 48000)"
        );
        // Shared-mode mix is 32-bit float; 16 means PCM. (No subtype-GUID dance —
        // bit depth is a reliable enough discriminator for the mix format.)
        let is_float = bits == 32;
        anyhow::ensure!(
            is_float || bits == 16,
            "unsupported WASAPI bit depth {bits} (expected 32-bit float or 16-bit PCM)"
        );

        // 200 ms loopback buffer (units of 100 ns). Periodicity 0 = default.
        let init = client.Initialize(
            AUDCLNT_SHAREMODE_SHARED,
            AUDCLNT_STREAMFLAGS_LOOPBACK,
            200 * 10_000,
            0,
            pwfx,
            None,
        );
        CoTaskMemFree(Some(pwfx as *const _));
        init.map_err(|e| anyhow::anyhow!("IAudioClient::Initialize(loopback): {e}"))?;

        let capture: IAudioCaptureClient = client
            .GetService()
            .map_err(|e| anyhow::anyhow!("GetService IAudioCaptureClient: {e}"))?;
        client
            .Start()
            .map_err(|e| anyhow::anyhow!("IAudioClient::Start: {e}"))?;

        let mut enc = OpusEncoder::new(bitrate)?;
        let mut acc: Vec<i16> = Vec::with_capacity(FRAME_INTERLEAVED * 2);
        let mut frames = 0usize;

        let result = 'cap: loop {
            if max_frames.is_some_and(|m| frames >= m) {
                break 'cap Ok(frames);
            }
            match capture.GetNextPacketSize() {
                Ok(0) | Err(_) => {
                    // Idle endpoint delivers nothing; poll (loopback is change-driven).
                    std::thread::sleep(std::time::Duration::from_millis(5));
                }
                Ok(_) => {
                    let mut pdata: *mut u8 = std::ptr::null_mut();
                    let mut nframes: u32 = 0;
                    let mut flags: u32 = 0;
                    if let Err(e) =
                        capture.GetBuffer(&mut pdata, &mut nframes, &mut flags, None, None)
                    {
                        break 'cap Err(anyhow::anyhow!("GetBuffer: {e}"));
                    }
                    let n = nframes as usize;
                    if n > 0 {
                        if flags & BUFFERFLAGS_SILENT != 0 {
                            acc.resize(acc.len() + n * CHANNELS, 0i16);
                        } else if is_float {
                            let s = slice::from_raw_parts(pdata as *const f32, n * channels);
                            for f in 0..n {
                                let base = f * channels;
                                let l = s[base];
                                let r = if channels >= 2 { s[base + 1] } else { l };
                                acc.push(f32_to_i16(l));
                                acc.push(f32_to_i16(r));
                            }
                        } else {
                            let s = slice::from_raw_parts(pdata as *const i16, n * channels);
                            for f in 0..n {
                                let base = f * channels;
                                let l = s[base];
                                let r = if channels >= 2 { s[base + 1] } else { l };
                                acc.push(l);
                                acc.push(r);
                            }
                        }
                    }
                    let _ = capture.ReleaseBuffer(nframes);
                }
            }

            // Emit every complete 20 ms frame we've accumulated.
            while acc.len() >= FRAME_INTERLEAVED {
                let frame: Vec<i16> = acc.drain(..FRAME_INTERLEAVED).collect();
                match enc.encode_frame(&frame) {
                    Ok(pkt) => on_packet(pkt),
                    Err(e) => break 'cap Err(e),
                }
                frames += 1;
            }
        };

        let _ = client.Stop();
        result
    }
}

/// Capture isn't wired up on this platform (only Linux PipeWire + Windows WASAPI).
#[cfg(not(any(target_os = "linux", target_os = "windows")))]
pub fn capture_opus(
    _device: Option<&str>,
    _bitrate: i32,
    _max_frames: Option<usize>,
    _on_packet: impl FnMut(Vec<u8>),
) -> anyhow::Result<usize> {
    anyhow::bail!("audio capture not implemented on this platform")
}

#[cfg(all(test, target_os = "linux"))]
mod tests {
    use super::*;

    const SINK_INPUTS: &str = "Sink Input #15368
\tDriver: PipeWire
\tOwner Module: n/a
\tClient: 15367
\tSink: 52
\tProperties:
\t\tapplication.name = \"savagewind\"
\t\tnode.name = \"savagewind\"
Sink Input #200
\tClient: 199
\tSink: 2436
\tProperties:
\t\tapplication.process.id = \"4242\"
";

    #[test]
    fn sink_inputs_parse_with_and_without_own_pid() {
        let v = parse_sink_inputs(SINK_INPUTS);
        assert_eq!(
            v,
            vec![
                SinkInput {
                    id: "15368".into(),
                    sink: Some("52".into()),
                    client: Some("15367".into()),
                    pid: None,
                },
                SinkInput {
                    id: "200".into(),
                    sink: Some("2436".into()),
                    client: Some("199".into()),
                    pid: Some("4242".into()),
                },
            ]
        );
    }

    #[test]
    fn native_pipewire_stream_pid_comes_from_its_client() {
        let clients = "Client #15367
\tDriver: PipeWire
\tProperties:
\t\tapplication.process.binary = \"savagewind\"
\t\tapplication.process.id = \"93026\"
Client #32
\tProperties:
\t\tapplication.process.id = \"1315\"
";
        let pids = parse_client_pids(clients);
        assert_eq!(pids.get("15367").map(String::as_str), Some("93026"));
        assert_eq!(pids.get("32").map(String::as_str), Some("1315"));
    }

    #[test]
    fn sink_index_found_by_exact_name() {
        let sinks =
            "52\talsa_output.pci-0000_0c_00.4.iec958-stereo\tPipeWire\ts32le 2ch 48000Hz\tRUNNING
2436\tpharos_stream\tPipeWire\tfloat32le 2ch 48000Hz\tIDLE
";
        assert_eq!(
            sink_index_by_name(sinks, "pharos_stream").as_deref(),
            Some("2436")
        );
        assert_eq!(sink_index_by_name(sinks, "pharos"), None);
    }

    #[test]
    fn streamed_by_display_or_by_pulse_sink() {
        let env = |vars: &[&str]| vars.join("\0").into_bytes();
        // Rendering into the virtual display.
        assert!(environ_is_streamed(
            &env(&["HOME=/h", "WAYLAND_DISPLAY=wayland-1"]),
            "wayland-1",
            "pharos_stream"
        ));
        // Big Picture launch: gamescope's X display, but stream sink in env.
        assert!(environ_is_streamed(
            &env(&["DISPLAY=:2", "PULSE_SINK=pharos_stream"]),
            "wayland-1",
            "pharos_stream"
        ));
        // Desktop app: neither marker (prefix matches must not count).
        assert!(!environ_is_streamed(
            &env(&["WAYLAND_DISPLAY=wayland-0", "PULSE_SINK=pharos_stream_old"]),
            "wayland-1",
            "pharos_stream"
        ));
    }

    /// One 20 ms stereo frame of a sine wave, advancing `phase`.
    fn sine_frame(freq: f32, phase: &mut f32) -> Vec<i16> {
        let mut v = vec![0i16; FRAME_INTERLEAVED];
        let step = 2.0 * std::f32::consts::PI * freq / SAMPLE_RATE as f32;
        for s in 0..FRAME_SAMPLES {
            let val = (phase.sin() * 8000.0) as i16;
            v[s * 2] = val;
            v[s * 2 + 1] = val;
            *phase += step;
        }
        v
    }

    #[test]
    fn opus_round_trip_preserves_frame_and_carries_signal() {
        let mut enc = OpusEncoder::new(DEFAULT_BITRATE).unwrap();
        let mut dec = OpusDecoder::new().unwrap();
        let mut phase = 0.0f32;
        let mut total_energy: u64 = 0;
        // Opus has encoder lookahead, so energy appears after a frame or two —
        // summing across several frames is the robust check.
        for _ in 0..15 {
            let pcm = sine_frame(440.0, &mut phase);
            let pkt = enc.encode_frame(&pcm).unwrap();
            assert!(
                !pkt.is_empty() && pkt.len() < 4000,
                "sane opus packet size: {}",
                pkt.len()
            );
            let out = dec.decode_frame(&pkt).unwrap();
            assert_eq!(out.len(), FRAME_INTERLEAVED, "decodes to one full frame");
            total_energy += out
                .iter()
                .map(|&s| (s as i64 * s as i64) as u64)
                .sum::<u64>();
        }
        assert!(
            total_energy > 0,
            "decoded audio must carry the tone, not silence"
        );
    }

    #[test]
    fn encode_rejects_wrong_frame_size() {
        let mut enc = OpusEncoder::new(DEFAULT_BITRATE).unwrap();
        assert!(enc.encode_frame(&[0i16; 100]).is_err());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn monitor_links_downmix_to_stereo() {
        let ports = "hw:monitor_FL\nhw:monitor_FR\nhw:monitor_FC\nhw2:monitor_FL\n";
        let got = monitor_links(ports, "hw", "st");
        let want = [
            ("hw:monitor_FL", "st:playback_FL"),
            ("hw:monitor_FR", "st:playback_FR"),
            ("hw:monitor_FC", "st:playback_FL"),
            ("hw:monitor_FC", "st:playback_FR"),
        ]
        .map(|(a, b)| (a.to_string(), b.to_string()));
        assert_eq!(got, want);
    }

    /// Links one silent test sink into another and checks the sound arrives, then
    /// stops. Needs live PipeWire; plays nothing through the speakers.
    #[cfg(target_os = "linux")]
    #[test]
    #[ignore]
    fn desktop_audio_reaches_stream_sink() {
        let desk = NullSink::create("pharos_test_desk").unwrap();
        let stream = NullSink::create("pharos_test_stream").unwrap();
        let mut tone = std::process::Command::new("sh")
            .args([
                "-c",
                "head -c 4000000 /dev/urandom | pacat --device=pharos_test_desk",
            ])
            .spawn()
            .unwrap();
        // Loudest decoded sample over ~1 s of the stream sink.
        let peak = || {
            let mut dec = OpusDecoder::new().unwrap();
            let mut peak = 0u16;
            capture_opus(Some(&stream.monitor()), DEFAULT_BITRATE, Some(50), |pkt| {
                let pcm = dec.decode_frame(&pkt).unwrap();
                peak = peak.max(pcm.iter().map(|s| s.unsigned_abs()).max().unwrap_or(0));
            })
            .unwrap();
            peak
        };
        let mut audio = DesktopAudio::default();
        std::thread::sleep(std::time::Duration::from_millis(500));
        let before = peak();
        audio.follow(Some(desk.sink_name()), stream.sink_name());
        audio.follow(Some(desk.sink_name()), stream.sink_name()); // idempotent
        let during = peak();
        audio.follow(None, stream.sink_name());
        std::thread::sleep(std::time::Duration::from_millis(300));
        let after = peak();
        let _ = tone.kill();
        let _ = tone.wait();
        assert!(before < 50, "silent before linking: {before}");
        assert!(during > 1000, "audible while linked: {during}");
        assert!(after < 50, "silent after unlinking: {after}");
    }

    /// Needs a live PipeWire/Pulse server, so it's ignored in CI. Run locally:
    /// `cargo test -p media-audio -- --ignored`.
    #[test]
    #[ignore]
    fn capture_smoke() {
        let n = capture_opus(None, DEFAULT_BITRATE, Some(25), |pkt| {
            assert!(!pkt.is_empty())
        })
        .expect("capture from the default monitor");
        assert_eq!(n, 25, "captured the requested number of frames");
    }
}
