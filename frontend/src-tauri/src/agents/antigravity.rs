use super::*;
use serde_json::{json, Value};

#[cfg(test)]
mod tests;

pub(crate) const ANTIGRAVITY_CONNECTION_FILE: &str = "cpa-connection.json";
const CLI_MODEL_LABEL: &str = "CPA (EasyCLIProxyAPI)";
const CLI_MODEL_PATH: [&str; 4] = ["customModelsConfig", "customModels", CLI_MODEL_LABEL, "modelName"];

pub(crate) fn antigravity_config_paths(_client: AgentClient, home: &Path) -> Vec<PathBuf> {
    let directory = home.join(".gemini/antigravity-cli");
    vec![
        directory.join("settings.json"),
        directory.join(ANTIGRAVITY_CONNECTION_FILE),
    ]
}

#[cfg(windows)]
fn native_agy(home: &Path) -> PathBuf {
    agent_configuration_environment("LOCALAPPDATA")
        .unwrap_or_else(|| home.join("AppData/Local"))
        .join("agy/bin/agy.exe")
}

pub(crate) fn find_antigravity_cli(home: &Path) -> Option<PathBuf> {
    #[cfg(windows)]
    let native = native_agy(home);
    #[cfg(not(target_os = "windows"))]
    let native = home.join(".local/bin/agy");
    if agent_cli_executable(&native) {
        Some(native)
    } else {
        find_named_agent_executable(home, &["agy"])
    }
}

fn object_at<'a>(root: &'a mut Value, keys: &[&str]) -> Result<&'a mut Value, String> {
    let mut value = root;
    for key in keys {
        if !value.is_object() {
            return Err("Antigravity configuration field must be an object".into());
        }
        value = value
            .as_object_mut()
            .unwrap()
            .entry((*key).to_string())
            .or_insert_with(|| json!({}));
    }
    if !value.is_object() {
        return Err("Antigravity configuration field must be an object".into());
    }
    Ok(value)
}

pub(crate) fn build_antigravity_config(
    _client: AgentClient,
    path: &Path,
    existing: Option<&str>,
    origin: &str,
    api_key: &str,
    model: &str,
) -> Result<String, String> {
    let mut root = parse(path, existing)?;
    if !root.is_object() {
        return Err("Antigravity configuration root must be an object".into());
    }
    if path
        .file_name()
        .is_some_and(|n| n == ANTIGRAVITY_CONNECTION_FILE)
    {
        root["provider"] = json!(MANAGED_AGENT_PROVIDER_ID);
        root["baseUrl"] = json!(origin);
        root["apiKey"] = json!(api_key);
        root["model"] = json!(model);
    } else {
        object_at(&mut root, &CLI_MODEL_PATH[..3])?["modelName"] = json!(model);
    }
    render(path, &root)
}

pub(crate) fn build_antigravity_updates(
    client: AgentClient,
    home: &Path,
    origin: &str,
    api_key: &str,
    model: &str,
    template: bool,
) -> Result<Vec<AgentFileUpdate>, String> {
    let paths = antigravity_config_paths(client, home);
    let mut inputs = if template {
        paths.iter().map(|path| (path.clone(), None)).collect()
    } else {
        config_images(&paths)?
    };
    // Older versions forced Gemini on every agy invocation. Recover the user's
    // provider, including an intentionally configured Gemini provider, on reapply.
    if !template && antigravity_has_marker(client, &paths)? {
        let settings = parse(&paths[0], text(inputs[0].1.as_deref())?)?;
        if settings["modelProvider"] == "gemini" && field(&settings, &CLI_MODEL_PATH).is_some() {
            if let Some(original) = prepare_recorded_integration_restore(client, &paths, &inputs)? {
                inputs[0].1 = original[0].1.clone();
            } else {
                let mut settings = settings;
                replace_field(&mut settings, &["modelProvider"], None);
                inputs[0].1 = Some(render(&paths[0], &settings)?.into_bytes());
            }
        }
    }
    inputs
        .into_iter()
        .map(|(path, before)| {
            let after = build_antigravity_config(
                client,
                &path,
                text(before.as_deref())?,
                origin,
                api_key,
                model,
            )?;
            Ok(AgentFileUpdate { path, after })
        })
        .collect()
}

fn managed_fields(_client: AgentClient, path: &Path) -> Vec<Vec<&'static str>> {
    if path
        .file_name()
        .is_some_and(|n| n == ANTIGRAVITY_CONNECTION_FILE)
    {
        ["provider", "baseUrl", "apiKey", "model"]
            .into_iter()
            .map(|k| vec![k])
            .collect()
    } else {
        vec![vec!["modelProvider"], CLI_MODEL_PATH.to_vec()]
    }
}

fn field<'a>(root: &'a Value, keys: &[&str]) -> Option<&'a Value> {
    keys.iter().try_fold(root, |v, k| v.get(*k))
}

fn replace_field(root: &mut Value, keys: &[&str], value: Option<&Value>) {
    let Some(map) = root.as_object_mut() else {
        return;
    };
    if keys.len() == 1 {
        if let Some(value) = value {
            map.insert(keys[0].into(), value.clone());
        } else {
            map.remove(keys[0]);
        }
    } else {
        if value.is_some() {
            map.entry(keys[0]).or_insert_with(|| json!({}));
        }
        if let Some(child) = map.get_mut(keys[0]) {
            replace_field(child, &keys[1..], value);
            if child.as_object().is_some_and(|m| m.is_empty()) {
                map.remove(keys[0]);
            }
        }
    }
}

pub(crate) fn restore_antigravity_config(
    client: AgentClient,
    path: &Path,
    current: &str,
    original: Option<&str>,
) -> Result<Option<String>, String> {
    let mut root = parse(path, Some(current))?;
    let before = parse(path, original)?;
    for keys in managed_fields(client, path) {
        replace_field(&mut root, &keys, field(&before, &keys));
    }
    if original.is_none() && root.as_object().is_some_and(|m| m.is_empty()) {
        Ok(None)
    } else {
        render(path, &root).map(Some)
    }
}

pub(crate) fn antigravity_has_marker(
    _client: AgentClient,
    paths: &[PathBuf],
) -> Result<bool, String> {
    let path = paths.get(1).ok_or("Antigravity CLI configuration path is missing")?;
    let root = parse(path, read_optional_text(path)?.as_deref())?;
    Ok(root.get("provider").and_then(Value::as_str) == Some(MANAGED_AGENT_PROVIDER_ID))
}

pub(crate) fn inspect_antigravity_config(
    _client: AgentClient,
    paths: &[PathBuf],
    port: u16,
    api_key: &str,
) -> Result<(bool, Option<String>), String> {
    let settings = parse(&paths[0], read_optional_text(&paths[0])?.as_deref())?;
    let origin = managed_core_loopback_origin(port);
    let path = paths.get(1).ok_or("Antigravity CLI configuration path is missing")?;
    let connection = parse(path, read_optional_text(path)?.as_deref())?;
    let model = connection
        .get("model")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    let configured = model.is_some()
        && field(&settings, &CLI_MODEL_PATH).and_then(Value::as_str) == model.as_deref()
        && connection.get("provider").and_then(Value::as_str)
            == Some(MANAGED_AGENT_PROVIDER_ID)
        && connection.get("baseUrl").and_then(Value::as_str).is_some_and(|url| tool_base_url_matches(url, &origin, "antigravity-cli"))
        && connection.get("apiKey").and_then(Value::as_str) == Some(api_key);
    Ok((configured, model))
}

pub(crate) fn prepare_antigravity_removal(
    client: AgentClient,
    paths: &[PathBuf],
) -> Result<Images, String> {
    if !antigravity_has_marker(client, paths)? {
        return Ok(Vec::new());
    }
    paths
        .iter()
        .map(|path| {
            let value = read_optional_text(path)?
                .map(|current| restore_antigravity_config(client, path, &current, None))
                .transpose()?
                .flatten();
            Ok((path.clone(), value.map(String::into_bytes)))
        })
        .collect()
}

pub(crate) fn antigravity_cli_helper_arguments(home: &Path) -> Vec<String> {
    vec!["--cpa-antigravity-cli".into(), path_to_string(home)]
}

// Keep the launcher out of backups: it depends on the local desktop installation,
// not on the saved model or key. The configuration transaction owns its rollback.
#[cfg(windows)]
pub(crate) fn stage_agyp_launcher(previous: &mut Images, target: &mut Images) -> Result<(), String> {
    const HEADER: &str = "@rem java-llm-proxy agyp\n@echo off\nsetlocal DisableDelayedExpansion\n\"";
    const ARGS: &str = "\" --cpa-antigravity-cli \"%USERPROFILE%\" %*\n";
    let [(settings, _), (connection_path, bytes)] = target.as_slice() else {
        return Err("Invalid Antigravity configuration paths".into());
    };
    let home = settings.ancestors().nth(3).ok_or("Invalid Antigravity settings path")?;
    let native = native_agy(home);
    let path = native.with_file_name("agyp.cmd");
    let old = read_agent_bytes(&path)?;
    let connection = parse(connection_path, text(bytes.as_deref())?)?;
    let enabled = native.is_file() && connection["provider"] == MANAGED_AGENT_PROVIDER_ID;
    if let Some(bytes) = &old {
        let script = String::from_utf8_lossy(bytes).replace("\r\n", "\n");
        let owned = script.strip_prefix(HEADER)
            .and_then(|s| s.strip_suffix(ARGS))
            .is_some_and(|exe| !exe.contains(['\r', '\n', '"']));
        if !owned {
            if enabled {
                return Err(format!("Existing agyp.cmd is not managed by CPA: {}", path.display()));
            }
            return Ok(());
        }
    }
    let next = if enabled {
        let exe = env::current_exe().map_err(|_| "Unable to locate CPA launch adapter")?;
        let exe = path_to_string(&exe).replace('%', "%%");
        Some(format!("{HEADER}{exe}{ARGS}").replace('\n', "\r\n").into_bytes())
    } else {
        None
    };
    previous.push((path.clone(), old));
    target.push((path, next));
    Ok(())
}

pub(crate) fn antigravity_helper_requested(args: &[std::ffi::OsString]) -> bool {
    args.get(1).is_some_and(|a| a == "--cpa-antigravity-cli")
}

fn antigravity_helper_command(args: &[std::ffi::OsString]) -> Result<Command, String> {
    if !antigravity_helper_requested(args) {
        return Err("Unknown Antigravity launch argument".into());
    }
    if args.iter().skip(3).any(|arg| matches!(
        arg.to_string_lossy().split('=').next(),
        Some("--settings" | "--gemini_dir" | "--model")
    )) {
        return Err("agyp manages --settings, --gemini_dir and --model. Use agy for custom settings".into());
    }
    let home = args
        .get(2)
        .map(PathBuf::from)
        .ok_or("Antigravity CLI launch arguments are missing the user directory")?;
    let paths = antigravity_config_paths(AgentClient::AntigravityCli, &home);
    let connection = parse(&paths[1], read_optional_text(&paths[1])?.as_deref())?;
    if connection.get("provider").and_then(Value::as_str) != Some(MANAGED_AGENT_PROVIDER_ID) {
        return Err("CPA configuration is disabled in Antigravity CLI. Apply the configuration again".into());
    }
    let key = connection
        .get("apiKey")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .ok_or("Antigravity CLI key is missing")?;
    let url = connection
        .get("baseUrl")
        .and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())
        .ok_or("Antigravity CLI address is missing")?;
    let model = connection
        .get("model")
        .and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())
        .ok_or("Antigravity CLI model is missing")?;
    let settings = parse(&paths[0], read_optional_text(&paths[0])?.as_deref())?;
    if field(&settings, &CLI_MODEL_PATH).and_then(Value::as_str) != Some(model) {
        return Err("Antigravity CLI configuration has changed. Apply the configuration again".into());
    }
    let executable = find_antigravity_cli(&home).ok_or("Antigravity CLI not found")?;
    let mut command = Command::new(executable);
    command
        .arg(format!("--gemini_dir={}", home.join(".gemini").display()))
        .arg(r#"--settings={"modelProvider":"gemini"}"#)
        .arg(format!("--model={CLI_MODEL_LABEL}"))
        .args(args.iter().skip(3))
        .env("GEMINI_API_KEY", key)
        .env("GOOGLE_GEMINI_BASE_URL", url);
    command.env_remove("GOOGLE_API_KEY");
    Ok(command)
}

pub(crate) fn run_antigravity_helper(args: &[std::ffi::OsString]) -> Result<i32, String> {
    #[cfg(windows)]
    unsafe {
        use windows_sys::Win32::{
            Storage::FileSystem::{GetFileType, FILE_TYPE_DISK, FILE_TYPE_PIPE},
            System::Console::{AttachConsole, GetStdHandle, SetStdHandle, STD_ERROR_HANDLE, STD_INPUT_HANDLE, STD_OUTPUT_HANDLE},
        };
        // AttachConsole can replace cmd.exe's redirected streams with console handles.
        let streams = [STD_INPUT_HANDLE, STD_OUTPUT_HANDLE, STD_ERROR_HANDLE].map(|id| {
            let handle = GetStdHandle(id);
            (id, handle, GetFileType(handle))
        });
        if AttachConsole(u32::MAX) != 0 {
            for (id, handle, kind) in streams {
                if matches!(kind, FILE_TYPE_DISK | FILE_TYPE_PIPE) {
                    SetStdHandle(id, handle);
                }
            }
        }
    }
    let mut command = antigravity_helper_command(args)?;
    #[cfg(unix)]
    {
        use std::os::unix::process::CommandExt;
        return Err(format!("Failed to start Antigravity: {}", command.exec()));
    }
    #[cfg(not(unix))]
    {
        let mut child = command
            .spawn()
            .map_err(|error| format!("Failed to start Antigravity: {error}"))?;
        #[cfg(target_os = "windows")]
        let job = match attach_child_to_windows_job(&child) {
            Ok(job) => job,
            Err(error) => {
                let _ = child.kill();
                let _ = child.wait();
                return Err(error);
            }
        };
        let result = child.wait();
        #[cfg(target_os = "windows")]
        close_windows_handle(job);
        if result.is_err() {
            let _ = child.kill();
            let _ = child.wait();
        }
        result
            .map(|s| s.code().unwrap_or(1))
            .map_err(|error| format!("Failed while waiting for Antigravity to exit: {error}"))
    }
}
