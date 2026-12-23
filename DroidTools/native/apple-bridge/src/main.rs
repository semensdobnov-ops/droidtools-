use isideload::{
    anisette::remote_v3::RemoteV3AnisetteProvider,
    auth::apple_account::{
        AppleAccount, TwoFactorCallbackParams, TwoFactorCallbackResponse,
    },
    dev::{
        developer_session::DeveloperSession,
        device_type::DeveloperDeviceType,
        devices::DevicesApi,
        teams::{DeveloperTeam, TeamsApi},
    },
    sideload::{
        SideloaderBuilder,
        builder::MaxCertsBehavior,
    },
    util::{
        callbacks::MaxCertsCallbackBox,
        fs_storage::FsStorage,
    },
};
use serde::Deserialize;
use plist::Value as PlistValue;
use serde_json::{Value, json};
use std::{
    fs::{self, File},
    io::{self, BufRead, Write},
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex as StdMutex,
        atomic::{AtomicBool, Ordering},
    },
    thread,
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tokio::sync::{Mutex, mpsc, oneshot};
use zeroize::Zeroizing;
use zip::{CompressionMethod, ZipWriter, write::SimpleFileOptions};

const DEFAULT_ANISETTE_URL: &str = "https://ani.jkcoxson.com";
const MAX_COMMAND_BYTES: usize = 1024 * 1024;
const MAX_IPA_BYTES: u64 = 2 * 1024 * 1024 * 1024;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Command {
    command: String,
    #[serde(default)]
    apple_id: String,
    #[serde(default)]
    password: String,
    #[serde(default)]
    anisette_url: String,
    #[serde(default)]
    action: String,
    #[serde(default)]
    code: String,
    #[serde(default)]
    number_id: Option<u32>,
    #[serde(default)]
    ipa_path: String,
    #[serde(default)]
    udid: String,
    #[serde(default)]
    device_name: String,
}

#[derive(Clone)]
struct ActiveSession {
    developer: DeveloperSession,
    apple_id: String,
    team: DeveloperTeam,
}

struct BridgeState {
    root: PathBuf,
    output: StdMutex<io::Stdout>,
    session: Mutex<Option<ActiveSession>>,
    pending_two_factor: Mutex<Option<oneshot::Sender<TwoFactorCallbackResponse>>>,
    busy: AtomicBool,
}

impl BridgeState {
    fn emit(&self, event: Value) {
        if let Ok(mut output) = self.output.lock() {
            let _ = serde_json::to_writer(&mut *output, &event);
            let _ = output.write_all(b"\n");
            let _ = output.flush();
        }
    }

    fn emit_error(&self, kind: &str, message: impl AsRef<str>) {
        self.emit(json!({
            "event": kind,
            "message": safe_message(message.as_ref())
        }));
    }

    fn begin_job(&self, kind: &str) -> bool {
        if self.busy.compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst).is_err() {
            self.emit_error("bridge_error", "Другая операция Apple ID уже выполняется.");
            return false;
        }
        self.emit(json!({"event": format!("{kind}_started")}));
        true
    }

    fn end_job(&self) {
        self.busy.store(false, Ordering::SeqCst);
    }
}

/// Apple listTeams uses type=Individual plus the single membership
/// "Xcode Free Provisioning" for the free Personal Team. Company teams and
/// paid Individual memberships must not be used by the free-signing flow.
fn is_free_personal_team(value: &PlistValue) -> bool {
    let Some(team) = value.as_dictionary() else {
        return false;
    };
    if team.get("type").and_then(PlistValue::as_string) != Some("Individual") {
        return false;
    }
    let Some(memberships) = team.get("memberships").and_then(PlistValue::as_array) else {
        return false;
    };
    memberships.len() == 1 && memberships[0]
        .as_dictionary()
        .and_then(|membership| membership.get("name"))
        .and_then(PlistValue::as_string)
        .is_some_and(|name| name.to_ascii_lowercase().contains("free"))
}

fn safe_message(value: &str) -> String {
    let cleaned = value
        .replace('\r', " ")
        .replace('\n', " ")
        .chars()
        .take(900)
        .collect::<String>();
    if cleaned.is_empty() {
        "Операция завершилась ошибкой без подробного сообщения.".to_string()
    } else {
        cleaned
    }
}

fn private_dir(path: &Path) -> Result<(), String> {
    fs::create_dir_all(path).map_err(|e| format!("Не удалось создать защищённую папку: {e}"))?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(path, fs::Permissions::from_mode(0o700))
            .map_err(|e| format!("Не удалось ограничить доступ к папке: {e}"))?;
    }
    Ok(())
}

async fn login(
    state: Arc<BridgeState>,
    command: Command,
) -> Result<(), String> {
    // Move the password into Zeroizing immediately, before any validation can return.
    let password = Zeroizing::new(command.password);
    let apple_id = command.apple_id.trim().to_lowercase();
    if apple_id.is_empty() || apple_id.len() > 200 || !apple_id.contains('@') {
        return Err("Проверь Apple ID.".into());
    }
    if password.is_empty() || password.len() > 200 {
        return Err("Введи пароль Apple ID.".into());
    }
    let anisette_url = if command.anisette_url.trim().is_empty() {
        DEFAULT_ANISETTE_URL.to_string()
    } else {
        command.anisette_url.trim().to_string()
    };
    let parsed = url::Url::parse(&anisette_url)
        .map_err(|_| "Адрес Anisette-сервера некорректен.")?;
    if !matches!(parsed.scheme(), "https") || parsed.host_str().is_none() {
        return Err("Для Anisette разрешён только полный HTTPS-адрес.".into());
    }

    let anisette_dir = state.root.join("anisette");
    private_dir(&anisette_dir)?;
    let storage_dir = state.root.join("sideload");
    private_dir(&storage_dir)?;

    let provider = RemoteV3AnisetteProvider::new(
        &anisette_url,
        Box::new(FsStorage::new(anisette_dir)),
        "0".to_string(),
    ).map_err(|e| format!("Не удалось подготовить Anisette: {e:?}"))?;

    let callback_state = state.clone();
    let callback = move |params: TwoFactorCallbackParams| {
        let callback_state = callback_state.clone();
        async move {
            let (answer_tx, answer_rx) = oneshot::channel();
            {
                let mut pending = callback_state.pending_two_factor.lock().await;
                *pending = Some(answer_tx);
            }

            let numbers = params.numbers.iter().map(|number| {
                json!({
                    "id": number.id,
                    "lastTwoDigits": number.last_two_digits,
                    "pushMode": number.push_mode
                })
            }).collect::<Vec<_>>();

            callback_state.emit(json!({
                "event": "two_factor_required",
                "unknown": params.unknown,
                "sms": params.sms,
                "numbers": numbers,
                "selectedNumberId": params.selected_number_id,
                "lastError": params.last_error
            }));

            match tokio::time::timeout(Duration::from_secs(300), answer_rx).await {
                Ok(Ok(response)) => Ok(response),
                _ => Ok(TwoFactorCallbackResponse::Abort),
            }
        }
    };

    let mut account = AppleAccount::builder(&apple_id)
        .anisette_provider(provider)
        .err_429_retries(Some(5))
        .login(password.as_str(), callback)
        .await
        .map_err(|e| format!("Вход Apple ID не выполнен: {e:?}"))?;

    // The password is not written to a file, preferences, or diagnostic output.
    drop(password);

    let mut developer = DeveloperSession::from_account(&mut account)
        .await
        .map_err(|e| format!("Не удалось открыть сессию Apple Developer: {e:?}"))?;

    // Select only the free Xcode Personal Team. If this Apple ID is also
    // attached to a paid or company team, never silently register the user's
    // iPhone or App IDs in that other team's developer account.
    let raw_teams = developer.send_dev_request_no_response(
        "https://developerservices2.apple.com/services/QH65B2/listTeams.action?clientId=XABBG36SBA",
        None
    ).await.map_err(|e| format!("Не удалось прочитать тип Apple Developer Team: {e:?}"))?;

    let free_team_id = raw_teams.get("teams")
        .and_then(PlistValue::as_array)
        .and_then(|entries| entries.iter().find(|entry| is_free_personal_team(entry)))
        .and_then(PlistValue::as_dictionary)
        .and_then(|team| team.get("teamId"))
        .and_then(PlistValue::as_string)
        .map(str::to_owned)
        .ok_or_else(|| "Apple не подтвердила бесплатную Personal Team (Xcode Free Provisioning). Платная или организационная команда не будет выбрана. Проверь, что у Apple ID доступна личная бесплатная команда.".to_string())?;

    let teams = developer.list_teams().await
        .map_err(|e| format!("Не удалось получить список команд Apple: {e:?}"))?;
    let team = teams.into_iter().find(|team| team.team_id == free_team_id)
        .ok_or_else(|| "Apple не вернула подтверждённую Personal Team в списке команд.".to_string())?;

    {
        let mut current = state.session.lock().await;
        *current = Some(ActiveSession {
            developer,
            apple_id: apple_id.clone(),
            team: team.clone(),
        });
    }

    state.emit(json!({
        "event": "login_success",
        "appleId": apple_id,
        "teamName": team.name.clone().unwrap_or_else(|| "Personal Team".to_string())
    }));
    Ok(())
}

async fn handle_two_factor(state: &BridgeState, command: Command) {
    let response = match command.action.as_str() {
        "submit_code" => {
            if command.code.len() != 6 || !command.code.bytes().all(|b| b.is_ascii_digit()) {
                state.emit_error("two_factor_error", "Код должен содержать ровно 6 цифр.");
                return;
            }
            TwoFactorCallbackResponse::SubmitCode(command.code)
        }
        "send_to_devices" => TwoFactorCallbackResponse::SendToDevices,
        "resend" => TwoFactorCallbackResponse::ResendCode,
        "send_sms" => match command.number_id {
            Some(id) => TwoFactorCallbackResponse::SendSms(id),
            None => {
                state.emit_error("two_factor_error", "Не выбран доверенный номер.");
                return;
            }
        },
        "abort" => TwoFactorCallbackResponse::Abort,
        _ => {
            state.emit_error("two_factor_error", "Неизвестный способ подтверждения.");
            return;
        }
    };

    let pending = state.pending_two_factor.lock().await.take();
    if let Some(sender) = pending {
        let _ = sender.send(response);
    } else {
        state.emit_error("two_factor_error", "Сейчас Apple не ожидает код подтверждения.");
    }
}

async fn sign_ipa(state: Arc<BridgeState>, command: Command) -> Result<(), String> {
    let active = state.session.lock().await.clone()
        .ok_or_else(|| "Сначала выполни вход в Apple ID.".to_string())?;

    let ipa = PathBuf::from(command.ipa_path.trim());
    if !ipa.is_file() {
        return Err("Выбранный IPA-файл больше не найден.".into());
    }
    let size = fs::metadata(&ipa).map_err(|e| e.to_string())?.len();
    if size == 0 || size > MAX_IPA_BYTES {
        return Err("Размер IPA пустой или превышает 2 ГБ.".into());
    }
    if command.udid.trim().is_empty() || command.udid.len() > 128 ||
        !command.udid.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-') {
        return Err("iPhone не передал корректный UDID. Подключи iPhone по USB и повтори диагностику.".into());
    }

    let device_name = if command.device_name.trim().is_empty() {
        "DroidTools iPhone".to_string()
    } else {
        command.device_name.trim().chars().take(80).collect()
    };

    let mut developer = active.developer.clone();
    developer.ensure_device_registered(
        &active.team,
        &device_name,
        command.udid.trim(),
        DeveloperDeviceType::Ios,
    ).await.map_err(|e| format!("Не удалось зарегистрировать iPhone в Personal Team: {e:?}"))?;

    let signing_storage = state.root.join("sideload");
    private_dir(&signing_storage)?;
    let behavior: MaxCertsBehavior<MaxCertsCallbackBox> = MaxCertsBehavior::Error;
    let team_for_sign = active.team.clone();
    let team_name = active.team.name.clone().unwrap_or_else(|| "Personal Team".to_string());
    let mut sideloader = SideloaderBuilder::new(developer, active.apple_id)
        .storage(Box::new(FsStorage::new(signing_storage)))
        .machine_name("DroidTools".to_string())
        .max_certs_behavior(behavior)
        .delete_app_after_install(false)
        .build();

    state.emit(json!({"event": "sign_progress", "message": "Регистрирую устройство и подготавливаю профиль подписи…"}));

    let ipa_file_name = ipa.file_name()
        .and_then(|name| name.to_str())
        .ok_or_else(|| "Имя IPA-файла некорректно.".to_string())?
        .to_string();
    let cleanup_dir = std::env::temp_dir().join(format!("{ipa_file_name}_extracted"));
    // The temp root is private (TMPDIR is set by the Android process bridge).
    // Remove leftovers from an interrupted previous attempt before extracting.
    let _ = fs::remove_dir_all(&cleanup_dir);

    let progress_state = state.clone();
    let progress_callback = move |progress: f32| {
        let percent = (progress.clamp(0.0, 1.0) * 100.0).round() as u8;
        progress_state.emit(json!({
            "event": "sign_progress",
            "percent": percent,
            "message": format!("Подписание IPA и подготовка профилей… {percent}%")
        }));
        std::future::ready(())
    };

    let signing_result = sideloader.sign_app::<_, std::future::Ready<()>>(
        ipa.clone(),
        Some(team_for_sign),
        false,
        Some(progress_callback),
        None,
        Some(command.udid.trim()),
    ).await;

    let (signed_app, _special) = match signing_result {
        Ok(result) => result,
        Err(error) => {
            let _ = fs::remove_dir_all(&cleanup_dir);
            return Err(format!("Подписание IPA не удалось: {error:?}"));
        }
    };

    let signed_dir = state.root.join("signed");
    private_dir(&signed_dir)?;
    let stem = ipa.file_stem().and_then(|v| v.to_str()).unwrap_or("app");
    let safe_stem = stem.chars()
        .map(|c| if c.is_ascii_alphanumeric() || c == '-' || c == '_' { c } else { '_' })
        .take(70)
        .collect::<String>();
    let timestamp = SystemTime::now().duration_since(UNIX_EPOCH)
        .unwrap_or_default().as_secs();
    let output = signed_dir.join(format!("{safe_stem}-signed-{timestamp}.ipa"));

    let package_result = package_signed_app(&signed_app, &output);

    // Remove both the extracted IPA workspace used by isideload and the signed
    // bundle returned by it. Both paths are expected beneath private TMPDIR.
    let temp_root = std::env::temp_dir();
    if signed_app.starts_with(&temp_root) {
        let _ = fs::remove_dir_all(&signed_app);
    }
    let _ = fs::remove_dir_all(&cleanup_dir);

    if let Err(error) = package_result {
        let _ = fs::remove_file(&output);
        return Err(format!("IPA подписан, но архив не удалось собрать: {error}"));
    }

    let output_size = fs::metadata(&output).map_err(|e| e.to_string())?.len();
    state.emit(json!({
        "event": "signed_ipa_ready",
        "path": output.to_string_lossy(),
        "size": output_size,
        "teamName": team_name
    }));
    Ok(())
}

fn package_signed_app(app_path: &Path, output: &Path) -> Result<(), String> {
    if !app_path.is_dir() || app_path.extension().and_then(|x| x.to_str()) != Some("app") {
        return Err(format!("Подписчик вернул неожиданный каталог: {}", app_path.display()));
    }
    let output_file = File::create(output).map_err(|e| e.to_string())?;
    let mut zip = ZipWriter::new(output_file);
    zip.add_directory(
        "Payload/",
        SimpleFileOptions::default()
            .compression_method(CompressionMethod::Stored)
            .unix_permissions(0o755),
    ).map_err(|e| e.to_string())?;

    let app_name = app_path.file_name().and_then(|x| x.to_str())
        .ok_or_else(|| "Имя подписанного приложения некорректно.".to_string())?;
    write_tree(&mut zip, app_path, &format!("Payload/{app_name}"))?;
    zip.finish().map_err(|e| e.to_string())?;
    Ok(())
}

fn write_tree<W: Write + io::Seek>(
    zip: &mut ZipWriter<W>,
    local: &Path,
    archived: &str,
) -> Result<(), String> {
    let metadata = fs::symlink_metadata(local).map_err(|e| e.to_string())?;
    #[cfg(unix)]
    let mode = {
        use std::os::unix::fs::PermissionsExt;
        metadata.permissions().mode() & 0o777
    };
    #[cfg(not(unix))]
    let mode = if metadata.is_dir() { 0o755 } else { 0o644 };

    if metadata.file_type().is_symlink() {
        let target = fs::read_link(local).map_err(|e| e.to_string())?;
        let target = target.to_str().ok_or_else(|| "В IPA обнаружена ссылка с некорректным именем.".to_string())?;
        zip.add_symlink(
            archived,
            target.replace('\\', "/"),
            SimpleFileOptions::default().unix_permissions(mode),
        ).map_err(|e| e.to_string())?;
    } else if metadata.is_dir() {
        zip.add_directory(
            format!("{archived}/"),
            SimpleFileOptions::default()
                .compression_method(CompressionMethod::Stored)
                .unix_permissions(mode),
        ).map_err(|e| e.to_string())?;

        let mut children = fs::read_dir(local).map_err(|e| e.to_string())?
            .collect::<Result<Vec<_>, _>>().map_err(|e| e.to_string())?;
        children.sort_by_key(|entry| entry.file_name());
        for child in children {
            let name = child.file_name();
            let name = name.to_str().ok_or_else(|| "В IPA обнаружено имя файла не в UTF-8.".to_string())?;
            write_tree(zip, &child.path(), &format!("{archived}/{name}"))?;
        }
    } else if metadata.is_file() {
        zip.start_file(
            archived,
            SimpleFileOptions::default()
                .compression_method(CompressionMethod::Deflated)
                .compression_level(Some(1))
                .unix_permissions(mode),
        ).map_err(|e| e.to_string())?;
        let mut input = File::open(local).map_err(|e| e.to_string())?;
        io::copy(&mut input, zip).map_err(|e| e.to_string())?;
    } else {
        return Err(format!("Неподдерживаемый тип файла в приложении: {}", local.display()));
    }
    Ok(())
}

#[tokio::main]
async fn main() {
    if let Err(error) = isideload::init() {
        eprintln!("Не удалось инициализировать обработчик ошибок Apple Signing: {error:?}");
        std::process::exit(2);
    }

    let root = std::env::args().nth(1)
        .map(PathBuf::from)
        .unwrap_or_else(|| std::env::temp_dir().join("droidtools-apple-bridge"));
    if let Err(error) = private_dir(&root) {
        eprintln!("{error}");
        std::process::exit(2);
    }

    let state = Arc::new(BridgeState {
        root,
        output: StdMutex::new(io::stdout()),
        session: Mutex::new(None),
        pending_two_factor: Mutex::new(None),
        busy: AtomicBool::new(false),
    });

    state.emit(json!({"event": "bridge_ready", "version": env!("CARGO_PKG_VERSION")}));

    let (command_tx, mut command_rx) = mpsc::unbounded_channel::<Command>();
    thread::spawn(move || {
        let stdin = io::stdin();
        for line in stdin.lock().lines() {
            let Ok(line) = line else { break; };
            let line = Zeroizing::new(line);
            if line.len() > MAX_COMMAND_BYTES { continue; }
            if let Ok(command) = serde_json::from_str::<Command>(line.as_str()) {
                if command_tx.send(command).is_err() {
                    break;
                }
            }
        }
    });

    while let Some(command) = command_rx.recv().await {
        match command.command.as_str() {
            "login" => {
                if !state.begin_job("login") { continue; }
                let state = state.clone();
                tokio::spawn(async move {
                    let result = login(state.clone(), command).await;
                    if let Err(error) = result {
                        state.emit_error("login_failed", error);
                    }
                    state.end_job();
                });
            }
            "two_factor_response" => handle_two_factor(&state, command).await,
            "sign_ipa" => {
                if !state.begin_job("sign") { continue; }
                let state = state.clone();
                tokio::spawn(async move {
                    let result = sign_ipa(state.clone(), command).await;
                    if let Err(error) = result {
                        state.emit_error("sign_failed", error);
                    }
                    state.end_job();
                });
            }
            "logout" => {
                *state.session.lock().await = None;
                *state.pending_two_factor.lock().await = None;
                state.emit(json!({"event": "logged_out"}));
            }
            "shutdown" => {
                if let Some(sender) = state.pending_two_factor.lock().await.take() {
                    let _ = sender.send(TwoFactorCallbackResponse::Abort);
                }
                state.emit(json!({"event": "bridge_stopped"}));
                break;
            }
            _ => state.emit_error("bridge_error", "Неизвестная команда DroidTools."),
        }
    }
}


#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    fn team(xml: &str) -> PlistValue {
        let root: PlistValue = plist::from_reader(Cursor::new(xml.as_bytes())).unwrap();
        root.as_dictionary().unwrap().get("team").unwrap().clone()
    }

    #[test]
    fn recognizes_only_xcode_free_personal_team() {
        let personal = team(r#"<?xml version="1.0"?><plist version="1.0"><dict><key>team</key><dict><key>teamId</key><string>FREE123</string><key>type</key><string>Individual</string><key>memberships</key><array><dict><key>name</key><string>Xcode Free Provisioning</string></dict></array></dict></dict></plist>"#);
        assert!(is_free_personal_team(&personal));
    }

    #[test]
    fn does_not_select_paid_individual_or_company_team() {
        let paid_individual = team(r#"<?xml version="1.0"?><plist version="1.0"><dict><key>team</key><dict><key>teamId</key><string>PAID123</string><key>type</key><string>Individual</string><key>memberships</key><array><dict><key>name</key><string>Apple Developer Program</string></dict></array></dict></dict></plist>"#);
        let company = team(r#"<?xml version="1.0"?><plist version="1.0"><dict><key>team</key><dict><key>teamId</key><string>COMP123</string><key>type</key><string>Company/Organization</string><key>memberships</key><array><dict><key>name</key><string>Apple Developer Program</string></dict></array></dict></dict></plist>"#);
        assert!(!is_free_personal_team(&paid_individual));
        assert!(!is_free_personal_team(&company));
    }
}
