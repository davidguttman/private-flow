//! Optional Linux systemd socket worker. Each connection carries one request.
//! Only the model and VAD are reused; Voxtype creates a new decoder state per clip.
use sha2::{Digest, Sha256};
use std::env;
use std::io::{Read, Write};
use std::os::unix::net::UnixStream;
use std::path::Path;
use std::time::Duration;
use voxtype::config::{TranscriptionEngine, WhisperMode};
use voxtype::transcribe::{whisper::WhisperTranscriber, Transcriber};
use voxtype::vad::{create_vad, VoiceActivityDetector};
use voxtype::Config;

type WorkerResult<T> = Result<T, Box<dyn std::error::Error>>;
type ConfigDigest = [u8; 32];

/// Set on the length to ask only whether the audio contains speech: "1" (or unsure) or "0".
const SPEECH_CHECK: u32 = 1 << 31;

struct Request {
    digest: ConfigDigest,
    samples: Vec<f32>,
    speech_check: bool,
}

fn read_request(input: &mut impl Read) -> WorkerResult<Request> {
    let mut digest = [0; 32];
    let mut length = [0; 4];
    input.read_exact(&mut digest)?;
    input.read_exact(&mut length)?;
    // Match the bridge's 100 ms to 5 minute mono 16 kHz PCM16 limit.
    let length = u32::from_le_bytes(length);
    let speech_check = length & SPEECH_CHECK != 0;
    let length = (length & !SPEECH_CHECK) as usize;
    if !(3_200..=9_600_000).contains(&length) || !length.is_multiple_of(2) {
        return Err("invalid PCM length".into());
    }
    let mut pcm = vec![0; length];
    input.read_exact(&mut pcm)?;
    let samples = pcm
        .chunks_exact(2)
        .map(|s| i16::from_le_bytes([s[0], s[1]]) as f32 / 32768.)
        .collect();
    Ok(Request {
        digest,
        samples,
        speech_check,
    })
}

fn write_response(output: &mut impl Write, text: &str) -> WorkerResult<()> {
    if text.len() > 1024 * 1024 {
        return Err("oversized response".into());
    }
    output.write_all(b"OK\n")?;
    output.write_all(&(text.len() as u32).to_le_bytes())?;
    output.write_all(text.as_bytes())?;
    Ok(())
}

fn validated_config(source: &str, digest: &ConfigDigest) -> WorkerResult<Config> {
    // Only use the host's file, and only when it matches the bridge's snapshot.
    if Sha256::digest(source)[..] != *digest {
        return Err("settings changed".into());
    }
    let config: Config = toml::from_str(source)?;
    if config.engine != TranscriptionEngine::Whisper
        || config.whisper.effective_mode() != WhisperMode::Local
        || config.whisper.on_demand_loading
        || config.whisper.gpu_isolation
    {
        return Err("not configured for resident local Whisper".into());
    }
    Ok(config)
}

struct Engine {
    digest: ConfigDigest,
    model: Box<dyn Transcriber>,
    vad: Option<Box<dyn VoiceActivityDetector>>,
    /// Same detector, tuned to err on the side of hearing something.
    keen_vad: Option<Box<dyn VoiceActivityDetector>>,
}

fn keen(config: &Config) -> Config {
    let mut config = config.clone();
    config.vad.threshold = config.vad.threshold.min(0.2);
    config.vad.min_speech_duration_ms = config.vad.min_speech_duration_ms.min(30);
    config
}

impl Engine {
    fn may_contain_speech(&self, samples: &[f32]) -> WorkerResult<bool> {
        Ok(match &self.keen_vad {
            Some(vad) => vad.detect(samples)?.has_speech,
            None => true,
        })
    }

    fn transcribe(&self, samples: &[f32]) -> WorkerResult<String> {
        if let Some(vad) = &self.vad {
            if !vad.detect(samples)?.has_speech {
                return Ok(String::new());
            }
        }
        Ok(self.model.transcribe(samples)?)
    }
}

fn handle(mut stream: UnixStream, path: &Path, cache: &mut Option<Engine>) -> WorkerResult<()> {
    let timeout = Some(Duration::from_secs(10));
    stream.set_read_timeout(timeout)?;
    stream.set_write_timeout(timeout)?;
    let Request {
        digest,
        samples,
        speech_check,
    } = read_request(&mut stream)?;
    let source = std::fs::read_to_string(path)?;
    let config = validated_config(&source, &digest)?;
    if cache.as_ref().is_some_and(|engine| engine.digest != digest) {
        // Release the old model before loading another onto the GPU.
        *cache = None;
    }
    let engine = match cache {
        Some(engine) => engine,
        None => cache.insert(Engine {
            digest,
            vad: create_vad(&config)?,
            keen_vad: create_vad(&keen(&config))?,
            model: Box::new(WhisperTranscriber::new(&config.whisper)?),
        }),
    };
    if speech_check {
        let heard = engine.may_contain_speech(&samples)?;
        return write_response(&mut stream, if heard { "1" } else { "0" });
    }
    let text = engine.transcribe(&samples)?;
    write_response(&mut stream, &text)
}

fn main() -> WorkerResult<()> {
    let mut args = env::args_os().skip(1);
    let path = args.next().ok_or("expected Voxtype config path")?;
    if args.next().is_some()
        || env::var("LISTEN_PID")? != std::process::id().to_string()
        || env::var("LISTEN_FDS")? != "1"
        || env::var_os("LISTEN_FDS_FIRST_FD").is_some()
    {
        return Err("expected one systemd socket and one config path".into());
    }
    let listener = listenfd::ListenFd::from_env()
        .take_unix_listener(0)?
        .ok_or("missing Unix listener")?;
    let mut cache = None;
    for stream in listener.incoming() {
        // Close without OK on errors: the bridge falls back to the local CLI.
        // Never log errors with private settings, audio, or text.
        let _ = handle(stream?, Path::new(&path), &mut cache);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use sha2::{Digest, Sha256};

    const CONFIG: &str = include_str!("../../testdata/voxtype.toml");

    fn request(pcm: &[u8]) -> Vec<u8> {
        let mut bytes = Sha256::digest(CONFIG).to_vec();
        bytes.extend((pcm.len() as u32).to_le_bytes());
        bytes.extend(pcm);
        bytes
    }

    #[test]
    fn reads_digest_and_signed_little_endian_pcm() {
        let bytes = request(&[0x00, 0x80, 0x00, 0x40].repeat(800));
        let Request {
            digest,
            samples,
            speech_check,
        } = read_request(&mut bytes.as_slice()).unwrap();
        assert!(!speech_check);
        assert_eq!(digest, Sha256::digest(CONFIG)[..]);
        assert_eq!(samples.len(), 1600);
        assert_eq!(samples[..2], [-1., 0.5]);
    }

    #[test]
    fn rejects_invalid_pcm_sizes_and_truncation() {
        for bytes in [
            request(&[0; 3198]),
            request(&[0; 3201]),
            request(&vec![0; 9600002]),
        ] {
            assert!(read_request(&mut bytes.as_slice()).is_err());
        }
        let bytes = request(&[0; 3200]);
        for len in [0, 31, 35, 36, bytes.len() - 1] {
            assert!(read_request(&mut &bytes[..len]).is_err());
        }
    }

    #[test]
    fn rejects_stale_config_and_nonresident_or_nonlocal_modes() {
        let digest = Sha256::digest(CONFIG).into();
        assert!(validated_config(CONFIG, &digest).is_ok());
        assert!(validated_config(CONFIG, &[0; 32]).is_err());
        for config in [
            CONFIG.replace("local", "remote"),
            CONFIG.replace("whisper\"", "parakeet\""),
            CONFIG.replace("[whisper]", "[whisper]\non_demand_loading=true"),
            CONFIG.replace("[whisper]", "[whisper]\ngpu_isolation=true"),
            String::from("invalid toml"),
        ] {
            assert!(validated_config(&config, &Sha256::digest(&config).into()).is_err());
        }
    }

    #[test]
    fn frames_empty_and_multibyte_responses_and_limits_output() {
        let mut reply = Vec::new();
        write_response(&mut reply, "").unwrap();
        assert_eq!(reply, b"OK\n\0\0\0\0");
        reply.clear();
        write_response(&mut reply, "💬").unwrap();
        assert_eq!(reply, b"OK\n\x04\0\0\0\xf0\x9f\x92\xac");
        reply.clear();
        assert!(write_response(&mut reply, &"a".repeat(1024 * 1024 + 1)).is_err());
        assert!(reply.is_empty());
    }

    struct FakeModel;
    impl voxtype::transcribe::Transcriber for FakeModel {
        fn transcribe(&self, samples: &[f32]) -> Result<String, voxtype::error::TranscribeError> {
            assert!(samples[0] > 0.);
            Ok("speech".into())
        }
    }

    #[test]
    fn repeated_requests_reuse_engine_and_reject_mismatched_digest() {
        let mut cache = Some(Engine {
            digest: Sha256::digest(CONFIG).into(),
            model: Box::new(FakeModel),
            vad: None,
            keen_vad: None,
        });
        let path = Path::new(env!("CARGO_MANIFEST_DIR")).join("../testdata/voxtype.toml");
        for valid in [true, false, true] {
            let (mut client, worker) = UnixStream::pair().unwrap();
            let mut bytes = request(&[1; 3200]);
            if !valid {
                bytes[0] ^= 1;
            }
            client.write_all(&bytes).unwrap();
            assert_eq!(handle(worker, &path, &mut cache).is_ok(), valid);
            assert!(cache.is_some());
            let mut reply = Vec::new();
            client.read_to_end(&mut reply).unwrap();
            if valid {
                assert_eq!(reply, b"OK\n\x06\0\0\0speech");
            } else {
                assert!(reply.is_empty());
            }
        }
    }

    #[test]
    fn silence_skips_inference_and_speech_reaches_transcriber() {
        let source = format!("{CONFIG}\n[vad]\nenabled=true\nbackend='energy'");
        let digest = Sha256::digest(&source).into();
        let settings = validated_config(&source, &digest).unwrap();
        let engine = Engine {
            digest,
            vad: voxtype::vad::create_vad(&settings).unwrap(),
            keen_vad: voxtype::vad::create_vad(&keen(&settings)).unwrap(),
            model: Box::new(FakeModel),
        };
        assert_eq!(engine.transcribe(&[0.; 1600]).unwrap(), "");
        assert_eq!(engine.transcribe(&[0.3; 1600]).unwrap(), "speech");
        assert!(!engine.may_contain_speech(&[0.; 16000]).unwrap());
        assert!(engine.may_contain_speech(&[0.3; 16000]).unwrap());
        let mut unsure = engine;
        unsure.keen_vad = None;
        assert!(unsure.may_contain_speech(&[0.; 16000]).unwrap());
    }

    #[test]
    fn speech_check_is_a_flag_not_a_length() {
        let mut bytes = request(&[0; 3200]);
        bytes[35] |= 0x80;
        let request = read_request(&mut bytes.as_slice()).unwrap();
        assert!(request.speech_check && request.samples.len() == 1600);
    }
}
