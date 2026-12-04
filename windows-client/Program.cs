using System.Collections.Concurrent;
using System.Diagnostics;
using System.IO.Compression;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

var appDataDir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "SharingWindows");
Directory.CreateDirectory(appDataDir);
var settingsPath = Path.Combine(appDataDir, "sharing-settings.json");
var historyPath = Path.Combine(appDataDir, "transfer-history.json");
var blockedPath = Path.Combine(appDataDir, "blocked-guests.json");
var approvedPath = Path.Combine(appDataDir, "approved-guests.json");
var certPath = Path.Combine(appDataDir, "sharing-https.pfx");

var serverBuildId = DateTimeOffset.UtcNow.ToUnixTimeSeconds().ToString();
var wsJsonOpts = new JsonSerializerOptions { PropertyNamingPolicy = JsonNamingPolicy.CamelCase };
var settingsLock = new object();
var settings = LoadSettings(settingsPath);

var startupAddPaths = new List<string>();
for (int i = 0; i < args.Length; i++)
{
    if (args[i] == "--port" && i + 1 < args.Length && int.TryParse(args[i + 1], out int p) && p is >= 1024 and <= 65534)
        settings.Port = p;
    else if (args[i] == "--name" && i + 1 < args.Length)
        settings.HostName = args[++i].Trim();
    else if (args[i] == "--pin" && i + 1 < args.Length)
        settings.PinCode = args[++i].Trim();
    else if (args[i] == "--lang" && i + 1 < args.Length)
        settings.Language = args[++i].Trim();
    else if (args[i] == "--add" && i + 1 < args.Length)
        startupAddPaths.Add(args[++i]);
    else if (File.Exists(args[i]) || Directory.Exists(args[i]))
        startupAddPaths.Add(args[i]);
}
SaveSettings(settingsPath, settings);
Directory.CreateDirectory(settings.UploadDir);

var sharedFiles = new ConcurrentDictionary<string, SharedFileItem>();
foreach (var p in startupAddPaths) AddSharedPath(p, sharedFiles);

var historyLock = new object();
var fileMoveLock = new object();
var transferHistory = LoadHistory(historyPath);

int httpsPort = settings.Port + 1;
X509Certificate2? httpsCert = null;
string httpsError = "";
try { httpsCert = LoadOrCreateSelfSignedCert(certPath); }
catch (Exception ex) { httpsError = ex.Message; Console.WriteLine("HTTPS cert error: " + ex); }

var builder = WebApplication.CreateBuilder(args);
builder.WebHost.ConfigureKestrel(k =>
{
    k.Limits.MaxRequestBodySize = null;
    k.AllowSynchronousIO = true;
    k.ListenAnyIP(settings.Port);
    if (httpsCert != null)
    {
        k.ListenAnyIP(httpsPort, lo => lo.UseHttps(httpsCert));
    }
});

try { Console.OutputEncoding = Encoding.UTF8; } catch { }
NativeConsole.EnableAnsi();
var app = builder.Build();
app.UseWebSockets();

string webDist = Path.Combine(AppContext.BaseDirectory, "web_app");
if (!Directory.Exists(webDist))
    webDist = Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "..", "..", "..", "..", "web", "dist", "web_app"));
if (!Directory.Exists(webDist))
    webDist = Path.GetFullPath(Path.Combine(Directory.GetCurrentDirectory(), "..", "web", "dist", "web_app"));

string vazirFont = Path.Combine(webDist, "vazirmatn.ttf");
if (!File.Exists(vazirFont))
    vazirFont = Path.GetFullPath(Path.Combine(Directory.GetCurrentDirectory(), "..", "app", "src", "main", "res", "font", "vazirmatn.ttf"));
if (!File.Exists(vazirFont))
    vazirFont = Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "..", "..", "..", "..", "app", "src", "main", "res", "font", "vazirmatn.ttf"));

var chatHistory = new List<JsonElement>();
var chatLock = new object();
var chatSockets = new ConcurrentDictionary<string, LockedSocket>();
var mainSockets = new ConcurrentDictionary<string, LockedSocket>();
var rtcSockets = new ConcurrentDictionary<string, LockedSocket>();
string? activeBroadcasterId = null;

var verifiedIps = new ConcurrentDictionary<string, bool>();
var connectedGuests = new ConcurrentDictionary<string, GuestSession>();
var pendingJoinRequests = new ConcurrentDictionary<string, PendingJoinRequest>();
var approvedGuests = LoadApprovedGuests(approvedPath);
var kickedGuests = new ConcurrentDictionary<string, bool>();
var pausedGuests = new ConcurrentDictionary<string, bool>();
var blockedLock = new object();
var blockedGuests = LoadBlockedGuests(blockedPath);
var deniedGuests = new ConcurrentDictionary<string, bool>();
var wsSocketToClientId = new ConcurrentDictionary<string, string>();
var activeTransfers = new ConcurrentDictionary<string, LiveTransferState>();
var cancelledTransfers = new ConcurrentDictionary<string, bool>();
var completedTransferFiles = new ConcurrentDictionary<string, (string Path, string Name, long Size)>();
var contentRangeRegex = new Regex(@"bytes\s+(\d+)-(\d+)/(\d+)", RegexOptions.Compiled);
const int IO_BUFFER = 262144;
int restartExitCode = 0;

const string FAVICON_SVG = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0%" stop-color="#22d3ee"/><stop offset="100%" stop-color="#6366f1"/></linearGradient></defs><rect width="64" height="64" rx="16" fill="url(#g)"/><path d="M22 36l10-12 10 12M32 24v22M18 46h28" fill="none" stroke="#fff" stroke-width="5" stroke-linecap="round" stroke-linejoin="round"/></svg>""";

bool IsLocalHost(HttpContext ctx)
{
    var ip = ctx.Connection.RemoteIpAddress;
    if (ip == null) return false;
    return IPAddress.IsLoopback(ip) || ip.ToString() is "::1" or "127.0.0.1" or "::ffff:127.0.0.1";
}

string ResolveClientId(HttpContext ctx)
{
    var cid = ctx.Request.Headers["X-Client-Id"].ToString().Trim();
    if (string.IsNullOrEmpty(cid)) cid = ctx.Request.Query["cid"].ToString().Trim();
    if (string.IsNullOrEmpty(cid)) cid = ctx.Connection.RemoteIpAddress?.ToString() ?? "unknown";
    return cid;
}

string DetectDeviceLabel(string ua)
{
    if (string.IsNullOrWhiteSpace(ua)) return "Device";
    if (ua.Contains("Android", StringComparison.OrdinalIgnoreCase)) return "Android";
    if (ua.Contains("iPhone", StringComparison.OrdinalIgnoreCase)) return "iPhone";
    if (ua.Contains("iPad", StringComparison.OrdinalIgnoreCase)) return "iPad";
    if (ua.Contains("Windows", StringComparison.OrdinalIgnoreCase)) return "Windows";
    if (ua.Contains("Macintosh", StringComparison.OrdinalIgnoreCase)) return "macOS";
    if (ua.Contains("Linux", StringComparison.OrdinalIgnoreCase)) return "Linux";
    return "Browser";
}

bool IsBlockedGuest(string cid, string ip)
{
    lock (blockedLock)
    {
        return blockedGuests.Any(b =>
            (!string.IsNullOrEmpty(cid) && b.ClientId == cid) ||
            (!string.IsNullOrEmpty(ip) && b.Ip == ip));
    }
}

List<BlockedGuestItem> GetBlockedSnapshot()
{
    lock (blockedLock) return blockedGuests.OrderByDescending(b => b.BlockedAtMs).ToList();
}

string GetGuestStatus(HttpContext ctx)
{
    if (IsLocalHost(ctx)) return "host";
    var cid = ResolveClientId(ctx);
    var ip = ctx.Connection.RemoteIpAddress?.ToString() ?? "";
    if (IsBlockedGuest(cid, ip)) return "blocked";
    if (kickedGuests.ContainsKey(cid)) return "kicked";
    bool reqApproval;
    lock (settingsLock) reqApproval = settings.RequireGuestApproval;
    if (!reqApproval) return "approved";
    if (approvedGuests.ContainsKey(cid)) return "approved";
    if (deniedGuests.ContainsKey(cid)) return "denied";
    if (pendingJoinRequests.ContainsKey(cid)) return "pending";
    return "approval_required";
}

async Task BroadcastGuestsAsync()
{
    var payload = new
    {
        action = "guests-updated",
        guests = connectedGuests.Values.OrderByDescending(g => g.JoinedAtMs).ToList(),
        pending = pendingJoinRequests.Values.OrderByDescending(p => p.RequestedAtMs).ToList(),
        blocked = GetBlockedSnapshot()
    };
    await BroadcastMainEventAsync(payload);
}

void TouchGuest(HttpContext ctx)
{
    if (IsLocalHost(ctx)) return;
    if (GetGuestStatus(ctx) != "approved") return;
    var cid = ResolveClientId(ctx);
    var ip = ctx.Connection.RemoteIpAddress?.ToString() ?? "";
    var name = ResolvePeerName(ctx);
    var dev = DetectDeviceLabel(ctx.Request.Headers["User-Agent"].ToString());
    var proto = ctx.Request.IsHttps ? "HTTPS" : "HTTP";
    var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    bool isNew = !connectedGuests.ContainsKey(cid);
    connectedGuests.AddOrUpdate(cid,
        _ => new GuestSession(cid, name, ip, dev, proto, nowMs, pausedGuests.ContainsKey(cid)),
        (_, old) => old with { Name = string.IsNullOrWhiteSpace(name) ? old.Name : name, Ip = ip, DeviceInfo = dev, Protocol = proto });
    if (isNew) _ = BroadcastGuestsAsync();
}

bool IsAuthorized(HttpContext ctx)
{
    if (IsLocalHost(ctx)) return true;
    var gStatus = GetGuestStatus(ctx);
    if (gStatus != "approved") return false;
    string pin;
    lock (settingsLock) pin = settings.PinCode;
    if (string.IsNullOrEmpty(pin)) return true;
    var headerPin = ctx.Request.Headers["X-Sharing-Pin"].ToString().Trim();
    if (string.IsNullOrEmpty(headerPin)) headerPin = ctx.Request.Query["pin"].ToString().Trim();
    if (headerPin == pin) return true;
    var ip = ctx.Connection.RemoteIpAddress?.ToString() ?? "";
    return verifiedIps.ContainsKey(ip);
}

string ResolvePeerName(HttpContext ctx)
{
    var raw = ctx.Request.Headers["X-Client-Name"].ToString().Trim();
    if (string.IsNullOrEmpty(raw)) raw = ctx.Request.Query["name"].ToString().Trim();
    if (!string.IsNullOrEmpty(raw))
    {
        try { return Uri.UnescapeDataString(raw); } catch { return raw; }
    }
    return ctx.Connection.RemoteIpAddress?.ToString() ?? "Client";
}

void RecordHistory(string fileName, string filePath, long size, string peerName, bool isUpload, long durationMs)
{
    long safeDur = Math.Max(1, durationMs);
    long avgBps = (long)(size * 1000.0 / safeDur);
    var entry = new TransferHistoryItem(
        Guid.NewGuid().ToString(),
        fileName,
        filePath,
        Math.Max(0, size),
        string.IsNullOrWhiteSpace(peerName) ? "Peer" : peerName,
        isUpload,
        DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
        safeDur,
        avgBps
    );
    lock (historyLock)
    {
        transferHistory.Insert(0, entry);
        if (transferHistory.Count > 300) transferHistory.RemoveRange(300, transferHistory.Count - 300);
        SaveHistory(historyPath, transferHistory);
    }
}

async Task BroadcastMainEventAsync(object payload)
{
    var bytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(payload, wsJsonOpts));
    foreach (var kv in mainSockets)
    {
        await kv.Value.SendTextBytesAsync(bytes);
    }
}

async Task BroadcastTransferAsync(LiveTransferState st, string status, bool notifyStart = false)
{
    long elapsed = Math.Max(1, st.Watch.ElapsedMilliseconds);
    long spd = status == "active" ? (long)(st.Loaded * 1000.0 / elapsed) : 0;
    await BroadcastMainEventAsync(new
    {
        action = "transfer-update",
        id = st.Id,
        fileName = st.FileName,
        direction = st.IsUpload ? "receive" : "send",
        peer = st.PeerName,
        loaded = st.Loaded,
        total = st.Total,
        speed = spd,
        elapsedMs = elapsed,
        status,
        notifyStart,
        filePath = st.FinalPath ?? ""
    });
}

// ==================== FAVICON & CORE CONFIG ====================

app.MapGet("/favicon.ico", () =>
{
    var png = Path.Combine(webDist, "icon-192.png");
    return File.Exists(png) ? Results.File(png, "image/png") : Results.Content(FAVICON_SVG, "image/svg+xml");
});
app.MapGet("/favicon.svg", () => Results.Content(FAVICON_SVG, "image/svg+xml"));

app.MapGet("/get-app-config", (HttpContext ctx) =>
{
    TouchGuest(ctx);
    var ip = ctx.Connection.RemoteIpAddress?.ToString() ?? "";
    AppSettings snap;
    lock (settingsLock) snap = settings.Clone();
    var activeIp = ResolvePreferredLanIp(snap.SelectedInterfaceIp);
    return Results.Json(new
    {
        uiMode = snap.UiMode,
        themePreset = snap.ThemePreset,
        calendarType = snap.CalendarType,
        dir = snap.Language is "fa" or "ar" ? "rtl" : "ltr",
        language = snap.Language,
        browserIP = ip,
        hostName = snap.HostName,
        port = snap.Port,
        httpsPort = httpsCert != null ? httpsPort : 0,
        serverUrl = $"http://{activeIp}:{snap.Port}",
        httpsUrl = httpsCert != null ? $"https://{activeIp}:{httpsPort}" : "",
        httpsError,
        isHostLocal = IsLocalHost(ctx),
        isWindowsHost = true,
        buildId = serverBuildId,
        pinRequired = !string.IsNullOrEmpty(snap.PinCode),
        pinVerified = IsAuthorized(ctx),
        requireGuestApproval = snap.RequireGuestApproval,
        guestStatus = GetGuestStatus(ctx),
        guestPaused = !IsLocalHost(ctx) && pausedGuests.ContainsKey(ResolveClientId(ctx)),
        uploadAllowed = snap.UploadAllowed,
        allowGuestTransferControl = snap.AllowGuestTransferControl,
        uploadDir = snap.UploadDir,
        selectedInterfaceIp = activeIp
    });
});

app.MapGet("/check-upload-allowed", () =>
{
    bool allowed;
    lock (settingsLock) allowed = settings.UploadAllowed;
    return Results.Json(new { allowed });
});

app.MapGet("/live-transfers", (HttpContext ctx) =>
{
    TouchGuest(ctx);
    if (!IsLocalHost(ctx) && GetGuestStatus(ctx) != "approved") return Results.StatusCode(403);
    if (!IsAuthorized(ctx)) return Results.StatusCode(401);
    var list = activeTransfers.Values.Select(st =>
    {
        long el = Math.Max(1, st.Watch.ElapsedMilliseconds);
        return new
        {
            id = st.Id,
            fileName = st.FileName,
            direction = st.IsUpload ? "receive" : "send",
            peer = st.PeerName,
            loaded = st.Loaded,
            total = st.Total,
            speed = (long)(st.Loaded * 1000.0 / el),
            elapsedMs = el,
            status = "active",
            filePath = st.FinalPath ?? ""
        };
    });
    return Results.Json(list);
});

app.MapPost("/pin-verify", async (HttpContext ctx) =>
{
    using var doc = await JsonDocument.ParseAsync(ctx.Request.Body);
    var entered = doc.RootElement.TryGetProperty("pin", out var p) ? p.GetString()?.Trim() ?? "" : "";
    string expected;
    lock (settingsLock) expected = settings.PinCode;
    bool ok = string.IsNullOrEmpty(expected) || expected == entered;
    var ip = ctx.Connection.RemoteIpAddress?.ToString() ?? "";
    var peer = ResolvePeerName(ctx);
    if (ok)
    {
        verifiedIps[ip] = true;
        await BroadcastMainEventAsync(new { action = "security-alert", @event = "pin_ok", peer, ip });
        return Results.Json(new { verified = true });
    }
    await BroadcastMainEventAsync(new { action = "security-alert", @event = "pin_fail", peer, ip });
    return Results.Json(new { verified = false }, statusCode: 401);
});

// ==================== PERSISTENT SETTINGS & NIC SCANNER ====================

app.MapGet("/host/settings", (HttpContext ctx) =>
{
    if (!IsLocalHost(ctx)) return Results.StatusCode(403);
    lock (settingsLock) return Results.Json(settings);
});

app.MapPost("/host/settings", async (HttpContext ctx) =>
{
    if (!IsLocalHost(ctx)) return Results.StatusCode(403);
    var patch = await JsonSerializer.DeserializeAsync<AppSettingsPatch>(ctx.Request.Body, new JsonSerializerOptions { PropertyNameCaseInsensitive = true });
    if (patch == null) return Results.BadRequest();

    bool portChanged = false, uiChanged = false, uploadChanged = false;
    AppSettings snap;
    lock (settingsLock)
    {
        if (!string.IsNullOrWhiteSpace(patch.HostName)) settings.HostName = patch.HostName.Trim();
        if (patch.PinCode != null) { settings.PinCode = patch.PinCode.Trim(); verifiedIps.Clear(); }
        if (patch.Port is >= 1024 and <= 65534 && patch.Port != settings.Port) { settings.Port = patch.Port.Value; portChanged = true; }
        if (patch.UploadAllowed.HasValue && patch.UploadAllowed.Value != settings.UploadAllowed) { settings.UploadAllowed = patch.UploadAllowed.Value; uploadChanged = true; }
        if (patch.AllowGuestTransferControl.HasValue) settings.AllowGuestTransferControl = patch.AllowGuestTransferControl.Value;
        if (patch.RequireGuestApproval.HasValue) settings.RequireGuestApproval = patch.RequireGuestApproval.Value;
        if (!string.IsNullOrWhiteSpace(patch.UploadDir))
        {
            var dir = patch.UploadDir.Trim();
            Directory.CreateDirectory(dir);
            settings.UploadDir = dir;
        }
        if (!string.IsNullOrWhiteSpace(patch.Language) && patch.Language != settings.Language) { settings.Language = patch.Language.Trim(); uiChanged = true; }
        if (!string.IsNullOrWhiteSpace(patch.UiMode) && patch.UiMode != settings.UiMode) { settings.UiMode = patch.UiMode.Trim(); uiChanged = true; }
        if (!string.IsNullOrWhiteSpace(patch.ThemePreset) && patch.ThemePreset != settings.ThemePreset) { settings.ThemePreset = patch.ThemePreset.Trim(); uiChanged = true; }
        if (!string.IsNullOrWhiteSpace(patch.CalendarType)) settings.CalendarType = patch.CalendarType.Trim();
        if (patch.SelectedInterfaceIp != null) settings.SelectedInterfaceIp = patch.SelectedInterfaceIp.Trim();
        SaveSettings(settingsPath, settings);
        snap = settings.Clone();
    }

    if (uploadChanged)
        await BroadcastMainEventAsync(new { action = "change-upload-state", upload_allowed = snap.UploadAllowed });
    if (uiChanged)
        await BroadcastMainEventAsync(new { action = "change-ui", uiMode = snap.UiMode, themePreset = snap.ThemePreset, language = snap.Language, dir = snap.Language is "fa" or "ar" ? "rtl" : "ltr" });

    var activeIp = ResolvePreferredLanIp(snap.SelectedInterfaceIp);
    return Results.Json(new
    {
        saved = true, portChanged,
        serverUrl = $"http://{activeIp}:{snap.Port}",
        httpsUrl = httpsCert != null ? $"https://{activeIp}:{snap.Port + 1}" : "",
        settings = snap
    });
});

app.MapPost("/host/restart", (HttpContext ctx, IHostApplicationLifetime lifetime) =>
{
    if (!IsLocalHost(ctx)) return Results.StatusCode(403);
    restartExitCode = 42;
    _ = Task.Run(async () => { await Task.Delay(350); lifetime.StopApplication(); });
    return Results.Json(new { restarting = true, port = settings.Port });
});

app.MapGet("/host/interfaces", (HttpContext ctx) =>
    IsLocalHost(ctx) ? Results.Json(GetNetworkInterfacesInfo()) : Results.StatusCode(403));

app.MapPost("/host/scan-devices", async (HttpContext ctx) =>
{
    if (!IsLocalHost(ctx)) return Results.StatusCode(403);
    string? targetIp; int scanPort;
    lock (settingsLock) { targetIp = settings.SelectedInterfaceIp; scanPort = settings.Port; }
    try
    {
        using var doc = await JsonDocument.ParseAsync(ctx.Request.Body);
        if (doc.RootElement.TryGetProperty("interfaceIp", out var ipEl) && !string.IsNullOrWhiteSpace(ipEl.GetString())) targetIp = ipEl.GetString();
        if (doc.RootElement.TryGetProperty("port", out var pEl) && pEl.TryGetInt32(out int cp)) scanPort = cp;
    }
    catch { }
    var baseIp = ResolvePreferredLanIp(targetIp);
    var servers = await ScanSubnetForSharingDevicesAsync(baseIp, scanPort);
    var combined = new List<object>();
    var seenIps = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

    foreach (var g in connectedGuests.Values.OrderByDescending(x => x.JoinedAtMs))
    {
        seenIps.Add(g.Ip);
        combined.Add(new { kind = "guest", hostName = g.Name, ip = g.Ip, port = scanPort, url = "", isSelf = false, deviceInfo = g.DeviceInfo, protocol = g.Protocol, joinedAtMs = g.JoinedAtMs, clientId = g.ClientId });
    }
    foreach (var s in servers)
    {
        seenIps.Add(s.Ip);
        combined.Add(new { kind = "server", hostName = s.HostName, ip = s.Ip, port = s.Port, url = s.Url, isSelf = s.IsSelf, deviceInfo = "Sharing", protocol = "HTTP", joinedAtMs = 0L, clientId = "" });
    }
    foreach (var arp in ReadLanArpNeighbors(baseIp))
    {
        if (seenIps.Add(arp.Ip))
            combined.Add(new { kind = "lan", hostName = arp.Ip, ip = arp.Ip, port = 0, url = "", isSelf = false, deviceInfo = arp.Mac, protocol = "LAN", joinedAtMs = 0L, clientId = "" });
    }
    return Results.Json(new { interfaceIp = baseIp, port = scanPort, devices = combined });
});

// ==================== HOST FILES, REVEAL & CANCEL ====================

app.MapPost("/host/pick-files", async (HttpContext ctx) =>
{
    if (!IsLocalHost(ctx)) return Results.StatusCode(403);
    var picked = await PickWindowsFilesAsync();
    int added = 0;
    foreach (var p in picked) if (File.Exists(p)) { AddSharedPath(p, sharedFiles); added++; }
    if (added > 0) await BroadcastMainEventAsync(new { action = "downloads-changed" });
    return Results.Json(new { added, total = sharedFiles.Count });
});

app.MapPost("/host/pick-folder", async (HttpContext ctx) =>
    IsLocalHost(ctx) ? Results.Json(new { folder = await PickWindowsFolderAsync() }) : Results.StatusCode(403));

app.MapPost("/host/remove-file", async (HttpContext ctx) =>
{
    if (!IsLocalHost(ctx)) return Results.StatusCode(403);
    using var doc = await JsonDocument.ParseAsync(ctx.Request.Body);
    var uuid = doc.RootElement.TryGetProperty("uuid", out var u) ? u.GetString() ?? "" : "";
    bool removed = sharedFiles.TryRemove(uuid, out _);
    if (removed) await BroadcastMainEventAsync(new { action = "downloads-changed" });
    return Results.Json(new { removed });
});

app.MapPost("/host/open-folder", (HttpContext ctx) =>
{
    if (!IsLocalHost(ctx)) return Results.StatusCode(403);
    string dir; lock (settingsLock) dir = settings.UploadDir;
    Directory.CreateDirectory(dir);
    if (RuntimeInformation.IsOSPlatform(OSPlatform.Windows))
        Process.Start(new ProcessStartInfo("explorer.exe", $"\"{dir}\"") { UseShellExecute = true });
    return Results.Json(new { ok = true, dir });
});

app.MapPost("/host/reveal-file", async (HttpContext ctx) =>
{
    if (!IsLocalHost(ctx)) return Results.StatusCode(403);
    using var doc = await JsonDocument.ParseAsync(ctx.Request.Body);
    var path = doc.RootElement.TryGetProperty("path", out var p) ? p.GetString() ?? "" : "";
    var uuid = doc.RootElement.TryGetProperty("uuid", out var u) ? u.GetString() ?? "" : "";
    if (string.IsNullOrEmpty(path) && !string.IsNullOrEmpty(uuid) && sharedFiles.TryGetValue(uuid, out var sf)) path = sf.FullPath;
    if (!string.IsNullOrEmpty(path) && File.Exists(path) && RuntimeInformation.IsOSPlatform(OSPlatform.Windows))
    {
        Process.Start(new ProcessStartInfo("explorer.exe", $"/select,\"{path}\"") { UseShellExecute = true });
        return Results.Json(new { ok = true });
    }
    return Results.NotFound();
});

app.MapPost("/rejoin-notify", async (HttpContext ctx) =>
{
    var peer = ResolvePeerName(ctx);
    var ip = ctx.Connection.RemoteIpAddress?.ToString() ?? "";
    await BroadcastMainEventAsync(new { action = "peer-rejoined", peer, ip });
    return Results.Json(new { ok = true });
});

app.MapPost("/protocol-switch/request", async (HttpContext ctx) =>
{
    if (!IsAuthorized(ctx)) return Results.StatusCode(401);
    using var doc = await JsonDocument.ParseAsync(ctx.Request.Body);
    var target = doc.RootElement.TryGetProperty("target", out var tEl) ? (tEl.GetString() ?? "https") : "https";
    var senderId = doc.RootElement.TryGetProperty("senderId", out var sEl) ? (sEl.GetString() ?? "") : "";
    if (target != "http" && target != "https") target = "https";
    var peer = ResolvePeerName(ctx);
    var ip = ctx.Connection.RemoteIpAddress?.ToString() ?? "";
    int p; lock (settingsLock) p = settings.Port;
    await BroadcastMainEventAsync(new
    {
        action = "protocol-switch-request",
        target,
        peer,
        ip,
        senderId,
        httpPort = p,
        httpsPort = p + 1
    });
    return Results.Json(new { ok = true });
});

app.MapPost("/protocol-switch/respond", async (HttpContext ctx) =>
{
    if (!IsAuthorized(ctx)) return Results.StatusCode(401);
    using var doc = await JsonDocument.ParseAsync(ctx.Request.Body);
    var accepted = doc.RootElement.TryGetProperty("accepted", out var aEl) && aEl.GetBoolean();
    var target = doc.RootElement.TryGetProperty("target", out var tEl) ? (tEl.GetString() ?? "https") : "https";
    var senderId = doc.RootElement.TryGetProperty("senderId", out var sEl) ? (sEl.GetString() ?? "") : "";
    var peer = ResolvePeerName(ctx);
    await BroadcastMainEventAsync(new
    {
        action = "protocol-switch-response",
        accepted,
        target,
        peer,
        senderId
    });
    return Results.Json(new { ok = true });
});

// ==================== REAL-TIME GUESTS, KICK & JOIN APPROVAL ====================

app.MapGet("/host/guests", (HttpContext ctx) =>
{
    if (!IsLocalHost(ctx)) return Results.StatusCode(403);
    return Results.Json(new
    {
        guests = connectedGuests.Values.OrderByDescending(g => g.JoinedAtMs).ToList(),
        pending = pendingJoinRequests.Values.OrderByDescending(p => p.RequestedAtMs).ToList(),
        blocked = GetBlockedSnapshot()
    });
});

app.MapGet("/guest/status", (HttpContext ctx) =>
{
    return Results.Json(new { status = GetGuestStatus(ctx) });
});

app.MapPost("/guest/request-join", async (HttpContext ctx) =>
{
    if (IsLocalHost(ctx)) return Results.Json(new { status = "host" });
    var cid = ResolveClientId(ctx);
    string reqName = ResolvePeerName(ctx);
    try
    {
        using var doc = await JsonDocument.ParseAsync(ctx.Request.Body);
        if (doc.RootElement.TryGetProperty("clientId", out var cEl) && !string.IsNullOrWhiteSpace(cEl.GetString())) cid = cEl.GetString()!.Trim();
        if (doc.RootElement.TryGetProperty("name", out var nEl) && !string.IsNullOrWhiteSpace(nEl.GetString())) reqName = nEl.GetString()!.Trim();
    }
    catch { }

    var reqIp = ctx.Connection.RemoteIpAddress?.ToString() ?? "";
    if (IsBlockedGuest(cid, reqIp)) return Results.Json(new { status = "blocked" });
    deniedGuests.TryRemove(cid, out _);
    kickedGuests.TryRemove(cid, out _);
    bool reqApproval;
    lock (settingsLock) reqApproval = settings.RequireGuestApproval;
    if (!reqApproval)
    {
        approvedGuests[cid] = true; SaveApprovedGuests(approvedPath, approvedGuests);
        return Results.Json(new { status = "approved" });
    }
    if (approvedGuests.ContainsKey(cid)) return Results.Json(new { status = "approved" });

    var ip = ctx.Connection.RemoteIpAddress?.ToString() ?? "";
    var ua = ctx.Request.Headers["User-Agent"].ToString();
    var req = new PendingJoinRequest(
        cid, reqName, ip, DetectDeviceLabel(ua),
        ctx.Request.IsHttps ? "HTTPS" : "HTTP",
        DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
    pendingJoinRequests[cid] = req;
    await BroadcastMainEventAsync(new { action = "join-request", request = req });
    await BroadcastGuestsAsync();
    return Results.Json(new { status = "pending" });
});

app.MapPost("/host/guests/approve", async (HttpContext ctx) =>
{
    if (!IsLocalHost(ctx)) return Results.StatusCode(403);
    using var doc = await JsonDocument.ParseAsync(ctx.Request.Body);
    var cid = doc.RootElement.TryGetProperty("clientId", out var cEl) ? (cEl.GetString() ?? "") : "";
    var approved = doc.RootElement.TryGetProperty("approved", out var aEl) && aEl.GetBoolean();
    if (!string.IsNullOrEmpty(cid))
    {
        pendingJoinRequests.TryRemove(cid, out _);
        if (approved)
        {
            kickedGuests.TryRemove(cid, out _);
            deniedGuests.TryRemove(cid, out _);
            approvedGuests[cid] = true; SaveApprovedGuests(approvedPath, approvedGuests);
        }
        else
        {
            approvedGuests.TryRemove(cid, out _); SaveApprovedGuests(approvedPath, approvedGuests);
            deniedGuests[cid] = true;
        }
        await BroadcastGuestsAsync();
    }
    return Results.Json(new { ok = true });
});

app.MapPost("/host/guests/kick", async (HttpContext ctx) =>
{
    if (!IsLocalHost(ctx)) return Results.StatusCode(403);
    using var doc = await JsonDocument.ParseAsync(ctx.Request.Body);
    var cid = doc.RootElement.TryGetProperty("clientId", out var cEl) ? (cEl.GetString() ?? "") : "";
    if (!string.IsNullOrEmpty(cid))
    {
        kickedGuests[cid] = true;
        approvedGuests.TryRemove(cid, out _); SaveApprovedGuests(approvedPath, approvedGuests);
        pendingJoinRequests.TryRemove(cid, out _);
        connectedGuests.TryRemove(cid, out _);
        var kickBytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(new { action = "kicked" }));
        foreach (var kv in wsSocketToClientId.ToArray())
        {
            if (kv.Value == cid && mainSockets.TryRemove(kv.Key, out var sock))
            {
                wsSocketToClientId.TryRemove(kv.Key, out _);
                try { await sock.SendTextBytesAsync(kickBytes); } catch { }
                try { await sock.Socket.CloseAsync(WebSocketCloseStatus.PolicyViolation, "Kicked by host", CancellationToken.None); } catch { }
            }
        }
        await BroadcastGuestsAsync();
    }
    return Results.Json(new { ok = true });
});

app.MapPost("/host/guests/block", async (HttpContext ctx) =>
{
    if (!IsLocalHost(ctx)) return Results.StatusCode(403);
    using var doc = await JsonDocument.ParseAsync(ctx.Request.Body);
    var cid = doc.RootElement.TryGetProperty("clientId", out var cEl) ? (cEl.GetString() ?? "") : "";
    var ip = doc.RootElement.TryGetProperty("ip", out var iEl) ? (iEl.GetString() ?? "") : "";
    var name = doc.RootElement.TryGetProperty("name", out var nEl) ? (nEl.GetString() ?? "") : "";
    var dev = doc.RootElement.TryGetProperty("deviceInfo", out var dEl) ? (dEl.GetString() ?? "") : "";
    if (connectedGuests.TryGetValue(cid, out var g))
    {
        if (string.IsNullOrEmpty(ip)) ip = g.Ip;
        if (string.IsNullOrEmpty(name)) name = g.Name;
        if (string.IsNullOrEmpty(dev)) dev = g.DeviceInfo;
    }
    else if (pendingJoinRequests.TryGetValue(cid, out var p))
    {
        if (string.IsNullOrEmpty(ip)) ip = p.Ip;
        if (string.IsNullOrEmpty(name)) name = p.Name;
        if (string.IsNullOrEmpty(dev)) dev = p.DeviceInfo;
    }
    if (!string.IsNullOrEmpty(cid) || !string.IsNullOrEmpty(ip))
    {
        var item = new BlockedGuestItem(Guid.NewGuid().ToString("N")[..10], cid, ip, string.IsNullOrEmpty(name) ? ip : name, dev, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
        lock (blockedLock)
        {
            blockedGuests.RemoveAll(b => (!string.IsNullOrEmpty(cid) && b.ClientId == cid) || (!string.IsNullOrEmpty(ip) && b.Ip == ip));
            blockedGuests.Insert(0, item);
            SaveBlockedGuests(blockedPath, blockedGuests);
        }
        if (!string.IsNullOrEmpty(cid))
        {
            approvedGuests.TryRemove(cid, out _); SaveApprovedGuests(approvedPath, approvedGuests);
            pendingJoinRequests.TryRemove(cid, out _);
            connectedGuests.TryRemove(cid, out _);
        }
        var blkBytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(new { action = "blocked" }, wsJsonOpts));
        foreach (var kv in wsSocketToClientId.ToArray())
        {
            bool match = (!string.IsNullOrEmpty(cid) && kv.Value == cid) ||
                         (connectedGuests.TryGetValue(kv.Value, out var cg) && !string.IsNullOrEmpty(ip) && cg.Ip == ip);
            if (match && mainSockets.TryRemove(kv.Key, out var sock))
            {
                wsSocketToClientId.TryRemove(kv.Key, out _);
                connectedGuests.TryRemove(kv.Value, out _);
                try { await sock.SendTextBytesAsync(blkBytes); } catch { }
                try { await sock.Socket.CloseAsync(WebSocketCloseStatus.PolicyViolation, "Blocked by host", CancellationToken.None); } catch { }
            }
        }
        await BroadcastGuestsAsync();
    }
    return Results.Json(new { ok = true });
});

app.MapPost("/host/guests/unblock", async (HttpContext ctx) =>
{
    if (!IsLocalHost(ctx)) return Results.StatusCode(403);
    using var doc = await JsonDocument.ParseAsync(ctx.Request.Body);
    var id = doc.RootElement.TryGetProperty("id", out var idEl) ? (idEl.GetString() ?? "") : "";
    lock (blockedLock)
    {
        var removed = blockedGuests.Where(b => b.Id == id).ToList();
        blockedGuests.RemoveAll(b => b.Id == id);
        foreach (var b in removed)
        {
            if (!string.IsNullOrEmpty(b.ClientId))
            {
                kickedGuests.TryRemove(b.ClientId, out _);
                deniedGuests.TryRemove(b.ClientId, out _);
            }
        }
        SaveBlockedGuests(blockedPath, blockedGuests);
    }
    await BroadcastGuestsAsync();
    return Results.Json(new { ok = true });
});

app.MapPost("/host/guests/pause", async (HttpContext ctx) =>
{
    if (!IsLocalHost(ctx)) return Results.StatusCode(403);
    using var doc = await JsonDocument.ParseAsync(ctx.Request.Body);
    var cid = doc.RootElement.TryGetProperty("clientId", out var cEl) ? (cEl.GetString() ?? "") : "";
    var paused = doc.RootElement.TryGetProperty("paused", out var pEl) && pEl.GetBoolean();
    if (!string.IsNullOrEmpty(cid))
    {
        if (paused) pausedGuests[cid] = true;
        else pausedGuests.TryRemove(cid, out _);
        if (connectedGuests.TryGetValue(cid, out var g))
            connectedGuests[cid] = g with { IsPaused = paused };

        var msgBytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(new { action = "guest-paused", paused }, wsJsonOpts));
        foreach (var kv in wsSocketToClientId.ToArray())
        {
            if (kv.Value == cid && mainSockets.TryGetValue(kv.Key, out var sock))
                await sock.SendTextBytesAsync(msgBytes);
        }
        await BroadcastGuestsAsync();
    }
    return Results.Json(new { ok = true });
});

app.MapPost("/transfer-cancel", async (HttpContext ctx) =>
{
    if (!IsAuthorized(ctx)) return Results.StatusCode(401);
    bool guestControl; lock (settingsLock) guestControl = settings.AllowGuestTransferControl;
    if (!IsLocalHost(ctx) && !guestControl) return Results.StatusCode(403);
    using var doc = await JsonDocument.ParseAsync(ctx.Request.Body);
    var id = doc.RootElement.TryGetProperty("id", out var el) ? el.GetString() ?? "" : "";
    if (!string.IsNullOrEmpty(id))
    {
        cancelledTransfers[id] = true;
        if (activeTransfers.TryRemove(id, out var st))
        {
            st.Cts.Cancel();
            if (!string.IsNullOrEmpty(st.PartPath) && File.Exists(st.PartPath))
                try { File.Delete(st.PartPath); } catch { }
            await BroadcastTransferAsync(st, "stopped");
        }
    }
    return Results.Json(new { ok = true });
});

// ==================== TRANSFER HISTORY + INLINE PLAYBACK/THUMBNAIL ====================

app.MapGet("/host/history", (HttpContext ctx) =>
{
    if (!IsAuthorized(ctx)) return Results.StatusCode(401);
    lock (historyLock)
    {
        var sentItems = transferHistory.Where(x => !x.IsUpload).ToList();
        var recvItems = transferHistory.Where(x => x.IsUpload).ToList();
        var enriched = transferHistory.Select(x => new
        {
            x.Id, x.FileName, x.FilePath, x.Size, x.PeerName, x.IsUpload, x.Timestamp, x.DurationMs, x.AvgSpeedBps,
            mime = GetMimeType(x.FileName),
            exists = !string.IsNullOrEmpty(x.FilePath) && File.Exists(x.FilePath)
        }).ToList();
        return Results.Json(new
        {
            items = enriched,
            summary = new
            {
                sentCount = sentItems.Count, sentBytes = sentItems.Sum(x => x.Size), sentDurationMs = sentItems.Sum(x => x.DurationMs),
                receivedCount = recvItems.Count, receivedBytes = recvItems.Sum(x => x.Size), receivedDurationMs = recvItems.Sum(x => x.DurationMs)
            }
        });
    }
});

app.MapGet("/history-file/{id}", (HttpContext ctx, string id) =>
{
    if (!IsAuthorized(ctx)) return Results.StatusCode(401);
    TransferHistoryItem? item;
    lock (historyLock) item = transferHistory.FirstOrDefault(x => x.Id == id);
    if (item == null || string.IsNullOrEmpty(item.FilePath) || !File.Exists(item.FilePath)) return Results.NotFound();
    ctx.Response.Headers.ContentDisposition = $"inline; filename*=UTF-8''{Uri.EscapeDataString(item.FileName)}";
    return Results.File(item.FilePath, GetMimeType(item.FileName), enableRangeProcessing: true);
});

app.MapGet("/transfer-file/{id}", (HttpContext ctx, string id) =>
{
    if (!IsAuthorized(ctx)) return Results.StatusCode(401);
    string? filePath = null, fileName = null;
    if (completedTransferFiles.TryGetValue(id, out var info) && File.Exists(info.Path))
    {
        filePath = info.Path; fileName = info.Name;
    }
    else
    {
        var reqName = ctx.Request.Query["name"].ToString().Trim();
        TransferHistoryItem? hist = null;
        lock (historyLock)
        {
            hist = transferHistory.FirstOrDefault(x => x.Id == id)
                ?? (!string.IsNullOrEmpty(reqName) ? transferHistory.FirstOrDefault(x => x.FileName == reqName) : null);
        }
        if (hist != null && !string.IsNullOrEmpty(hist.FilePath) && File.Exists(hist.FilePath))
        {
            filePath = hist.FilePath; fileName = hist.FileName;
        }
    }
    if (string.IsNullOrEmpty(filePath) || string.IsNullOrEmpty(fileName) || !File.Exists(filePath))
        return Results.NotFound();

    bool isDl = ctx.Request.Query["dl"].ToString() == "1";
    if (isDl) return Results.File(filePath, GetMimeType(fileName), fileDownloadName: fileName, enableRangeProcessing: true);
    ctx.Response.Headers.ContentDisposition = $"inline; filename*=UTF-8''{Uri.EscapeDataString(fileName)}";
    return Results.File(filePath, GetMimeType(fileName), enableRangeProcessing: true);
});

app.MapPost("/transfer-dismiss", async (HttpContext ctx) =>
{
    if (!IsAuthorized(ctx)) return Results.StatusCode(401);
    using var doc = await JsonDocument.ParseAsync(ctx.Request.Body);
    var id = doc.RootElement.TryGetProperty("id", out var idEl) ? (idEl.GetString() ?? "") : "";
    var fileName = doc.RootElement.TryGetProperty("fileName", out var fnEl) ? (fnEl.GetString() ?? "") : "";
    var senderId = doc.RootElement.TryGetProperty("senderId", out var sEl) ? (sEl.GetString() ?? "") : "";
    var peer = ResolvePeerName(ctx);
    await BroadcastMainEventAsync(new { action = "transfer-dismissed", id, fileName, peer, senderId });
    return Results.Json(new { ok = true });
});

app.MapPost("/transfer-resend", async (HttpContext ctx) =>
{
    if (!IsAuthorized(ctx)) return Results.StatusCode(401);
    using var doc = await JsonDocument.ParseAsync(ctx.Request.Body);
    var oldId = doc.RootElement.TryGetProperty("id", out var idEl) ? (idEl.GetString() ?? "") : "";
    var reqName = doc.RootElement.TryGetProperty("fileName", out var fnEl) ? (fnEl.GetString() ?? "") : "";
    string? filePath = null, fileName = null; long size = 0;
    if (completedTransferFiles.TryGetValue(oldId, out var info) && File.Exists(info.Path))
    {
        filePath = info.Path; fileName = info.Name; size = info.Size;
    }
    else
    {
        TransferHistoryItem? hist = null;
        lock (historyLock)
        {
            hist = transferHistory.FirstOrDefault(x => x.Id == oldId)
                ?? (!string.IsNullOrEmpty(reqName) ? transferHistory.FirstOrDefault(x => x.FileName == reqName) : null);
        }
        if (hist != null && !string.IsNullOrEmpty(hist.FilePath) && File.Exists(hist.FilePath))
        {
            filePath = hist.FilePath; fileName = hist.FileName; size = hist.Size;
        }
    }
    if (string.IsNullOrEmpty(filePath) || string.IsNullOrEmpty(fileName)) return Results.NotFound();

    var newId = Guid.NewGuid().ToString("N")[..12];
    completedTransferFiles[newId] = (filePath, fileName, size);
    var peer = ResolvePeerName(ctx);
    await BroadcastMainEventAsync(new
    {
        action = "transfer-update",
        id = newId,
        fileName,
        direction = IsLocalHost(ctx) ? "send" : "receive",
        peer,
        loaded = size,
        total = size,
        speed = size,
        elapsedMs = 1,
        status = "completed",
        notifyStart = true,
        filePath
    });
    return Results.Json(new { ok = true, id = newId });
});

app.MapPost("/host/history/clear", (HttpContext ctx) =>
{
    if (!IsLocalHost(ctx)) return Results.StatusCode(403);
    lock (historyLock) { transferHistory.Clear(); SaveHistory(historyPath, transferHistory); }
    return Results.Json(new { ok = true });
});

// ==================== USER, DOWNLOADS, PREVIEW, ZIP, UPLOAD ====================

app.MapPost("/update-user-name", async (HttpContext ctx) =>
{
    using var doc = await JsonDocument.ParseAsync(ctx.Request.Body);
    var name = doc.RootElement.TryGetProperty("username", out var u) ? u.GetString() ?? "Guest" : "Guest";
    return Results.Json(new { changed = true, username = name });
});

app.MapGet("/available-downloads", (HttpContext ctx) =>
{
    if (!IsAuthorized(ctx)) return Results.StatusCode(401);
    var list = sharedFiles.Values.Select(f => new { name = f.Name, size = f.Size, uuid = f.Uuid, hasSplits = false, mime = GetMimeType(f.Name) });
    return Results.Json(list);
});

app.MapGet("/download/{uuid}", async (HttpContext ctx, string uuid) =>
{
    if (!IsAuthorized(ctx)) { ctx.Response.StatusCode = 401; return; }
    if (!sharedFiles.TryGetValue(uuid, out var item) || !File.Exists(item.FullPath)) { ctx.Response.StatusCode = 404; return; }

    var peer = ResolvePeerName(ctx);
    var tid = $"dl_{Guid.NewGuid():N}";
    var state = new LiveTransferState(tid, item.Name, item.Size, peer, false, null) { FinalPath = item.FullPath };
    activeTransfers[tid] = state;

    ctx.Response.ContentType = GetMimeType(item.Name);
    ctx.Response.Headers.ContentDisposition = $"attachment; filename=\"{item.Name}\"";
    ctx.Response.ContentLength = item.Size;

    await BroadcastTransferAsync(state, "active", notifyStart: true);
    long lastEmit = 0;
    try
    {
        using var linked = CancellationTokenSource.CreateLinkedTokenSource(ctx.RequestAborted, state.Cts.Token);
        await using var fs = new FileStream(item.FullPath, FileMode.Open, FileAccess.Read, FileShare.Read, IO_BUFFER, useAsync: true);
        var buf = new byte[IO_BUFFER]; int n;
        while ((n = await fs.ReadAsync(buf, linked.Token)) > 0)
        {
            await ctx.Response.Body.WriteAsync(buf.AsMemory(0, n), linked.Token);
            state.Loaded += n;
            long ms = state.Watch.ElapsedMilliseconds;
            if (ms - lastEmit >= 180) { lastEmit = ms; await BroadcastTransferAsync(state, "active"); }
        }
        await ctx.Response.Body.FlushAsync(linked.Token);
        RecordHistory(item.Name, item.FullPath, item.Size, peer, false, state.Watch.ElapsedMilliseconds);
        await BroadcastTransferAsync(state, "completed");
    }
    catch { await BroadcastTransferAsync(state, "stopped"); }
    finally { activeTransfers.TryRemove(tid, out _); }
});

app.MapGet("/preview/{uuid}", (HttpContext ctx, string uuid) =>
{
    if (!IsAuthorized(ctx)) return Results.StatusCode(401);
    if (!sharedFiles.TryGetValue(uuid, out var item) || !File.Exists(item.FullPath)) return Results.NotFound();
    ctx.Response.Headers.ContentDisposition = $"inline; filename=\"{item.Name}\"";
    return Results.File(item.FullPath, GetMimeType(item.Name), enableRangeProcessing: true);
});

app.MapGet("/download-zip", async (HttpContext ctx) =>
{
    if (sharedFiles.IsEmpty) { ctx.Response.StatusCode = 404; await ctx.Response.WriteAsync("No files available"); return; }
    if (!IsAuthorized(ctx)) { ctx.Response.StatusCode = 401; return; }
    ctx.Response.ContentType = "application/zip";
    ctx.Response.Headers.ContentDisposition = "attachment; filename=\"Sharing-All-Files.zip\"";
    using var archive = new ZipArchive(ctx.Response.Body, ZipArchiveMode.Create, leaveOpen: true);
    foreach (var item in sharedFiles.Values)
    {
        if (!File.Exists(item.FullPath)) continue;
        var entry = archive.CreateEntry(item.Name, CompressionLevel.Fastest);
        await using var es = entry.Open();
        await using var fs = new FileStream(item.FullPath, FileMode.Open, FileAccess.Read, FileShare.Read, IO_BUFFER, useAsync: true);
        await fs.CopyToAsync(es, IO_BUFFER);
    }
});

app.MapPost("/upload/{*rawName}", async (HttpContext ctx, string rawName) =>
{
    if (!IsAuthorized(ctx)) return Results.StatusCode(401);
    if (!IsLocalHost(ctx) && pausedGuests.ContainsKey(ResolveClientId(ctx))) return Results.StatusCode(423);
    bool allowed; string currentUploadDir;
    lock (settingsLock) { allowed = settings.UploadAllowed; currentUploadDir = settings.UploadDir; }
    if (!allowed && !IsLocalHost(ctx)) return Results.StatusCode(423);
    Directory.CreateDirectory(currentUploadDir);

    var safeName = Path.GetFileName(Uri.UnescapeDataString(rawName).Replace('\\', '/'));
    if (string.IsNullOrWhiteSpace(safeName) || safeName is "." or "..") return Results.BadRequest("Invalid file name");
    var peer = ResolvePeerName(ctx);

    var rangeHeader = ctx.Request.Headers["Content-Range"].ToString();
    if (!string.IsNullOrEmpty(rangeHeader))
    {
        var m = contentRangeRegex.Match(rangeHeader);
        if (!m.Success) return Results.BadRequest();
        long start = long.Parse(m.Groups[1].Value);
        long end = long.Parse(m.Groups[2].Value);
        long total = long.Parse(m.Groups[3].Value);
        var uploadId = Regex.Replace(ctx.Request.Headers["X-Upload-Id"].ToString(), @"[^a-zA-Z0-9._-]", "_");
        if (string.IsNullOrEmpty(uploadId)) uploadId = safeName;

        if (cancelledTransfers.ContainsKey(uploadId)) return Results.StatusCode(499);

        var partPath = Path.Combine(currentUploadDir, $".{uploadId}.part");
        bool isNew = !activeTransfers.ContainsKey(uploadId);
        var state = activeTransfers.GetOrAdd(uploadId, _ => new LiveTransferState(uploadId, safeName, total, peer, !IsLocalHost(ctx), partPath));
        if (isNew) await BroadcastTransferAsync(state, "active", notifyStart: true);

        try
        {
            using var linked = CancellationTokenSource.CreateLinkedTokenSource(ctx.RequestAborted, state.Cts.Token);
            await using (var fs = new FileStream(partPath, FileMode.OpenOrCreate, FileAccess.Write, FileShare.None, IO_BUFFER, useAsync: true))
            {
                fs.Seek(start, SeekOrigin.Begin);
                var buf = new byte[IO_BUFFER]; int n; long writtenInChunk = 0; long lastEmit = state.Watch.ElapsedMilliseconds;
                while ((n = await ctx.Request.Body.ReadAsync(buf, linked.Token)) > 0)
                {
                    await fs.WriteAsync(buf.AsMemory(0, n), linked.Token);
                    writtenInChunk += n;
                    state.Loaded = Math.Max(state.Loaded, start + writtenInChunk);
                    long ms = state.Watch.ElapsedMilliseconds;
                    if (ms - lastEmit >= 180) { lastEmit = ms; await BroadcastTransferAsync(state, "active"); }
                }
            }
            if (end + 1 >= total)
            {
                string finalPath;
                lock (fileMoveLock)
                {
                    finalPath = GetUniquePath(currentUploadDir, safeName);
                    File.Move(partPath, finalPath, overwrite: true);
                }
                var finalName = Path.GetFileName(finalPath);
                state.Loaded = total; state.FinalPath = finalPath;
                completedTransferFiles[uploadId] = (finalPath, finalName, total);
                activeTransfers.TryRemove(uploadId, out _);
                RecordHistory(finalName, finalPath, total, peer, true, state.Watch.ElapsedMilliseconds);
                await BroadcastTransferAsync(state, "completed");
                return Results.Json(new { ok = true, status = 200, fileName = finalName, durationMs = state.Watch.ElapsedMilliseconds });
            }
            await BroadcastTransferAsync(state, "active");
            return Results.Json(new { ok = true, status = 206 }, statusCode: 206);
        }
        catch
        {
            if (cancelledTransfers.ContainsKey(uploadId))
            {
                activeTransfers.TryRemove(uploadId, out _);
                await BroadcastTransferAsync(state, "stopped");
                return Results.StatusCode(499);
            }
            return Results.StatusCode(500);
        }
    }

    var tid = $"up_{Guid.NewGuid():N}";
    var dest = GetUniquePath(currentUploadDir, safeName);
    var st = new LiveTransferState(tid, safeName, ctx.Request.ContentLength ?? 0, peer, !IsLocalHost(ctx), dest);
    activeTransfers[tid] = st;
    await BroadcastTransferAsync(st, "active", notifyStart: true);
    try
    {
        using var linked = CancellationTokenSource.CreateLinkedTokenSource(ctx.RequestAborted, st.Cts.Token);
        await using (var fs = new FileStream(dest, FileMode.Create, FileAccess.Write, FileShare.None, IO_BUFFER, useAsync: true))
        {
            var buf = new byte[IO_BUFFER]; int n; long lastEmit = 0;
            while ((n = await ctx.Request.Body.ReadAsync(buf, linked.Token)) > 0)
            {
                await fs.WriteAsync(buf.AsMemory(0, n), linked.Token);
                st.Loaded += n;
                long ms = st.Watch.ElapsedMilliseconds;
                if (ms - lastEmit >= 180) { lastEmit = ms; await BroadcastTransferAsync(st, "active"); }
            }
        }
        var fi = new FileInfo(dest); st.FinalPath = dest;
        completedTransferFiles[st.Id] = (dest, fi.Name, fi.Length);
        RecordHistory(fi.Name, dest, fi.Length, peer, true, st.Watch.ElapsedMilliseconds);
        await BroadcastTransferAsync(st, "completed");
        return Results.Json(new { ok = true, durationMs = st.Watch.ElapsedMilliseconds });
    }
    catch
    {
        if (File.Exists(dest)) try { File.Delete(dest); } catch { }
        await BroadcastTransferAsync(st, "stopped");
        return Results.StatusCode(500);
    }
    finally { activeTransfers.TryRemove(tid, out _); }
});

// ==================== THREAD-SAFE WEBSOCKETS ====================

app.MapGet("/get-all-messages", (HttpContext ctx) =>
{
    if (!IsAuthorized(ctx)) return Results.StatusCode(401);
    lock (chatLock) return Results.Json(chatHistory);
});

app.Map("/messages/ws", async (HttpContext ctx) =>
{
    if (!ctx.WebSockets.IsWebSocketRequest) { ctx.Response.StatusCode = 400; return; }
    using var ws = await ctx.WebSockets.AcceptWebSocketAsync();
    var id = Guid.NewGuid().ToString();
    var lws = new LockedSocket(ws);
    chatSockets[id] = lws;
    var buffer = new byte[16384];
    try
    {
        while (ws.State == WebSocketState.Open)
        {
            var res = await ws.ReceiveAsync(buffer, CancellationToken.None);
            if (res.MessageType == WebSocketMessageType.Close) break;
            var msg = Encoding.UTF8.GetString(buffer, 0, res.Count);
            try
            {
                using var doc = JsonDocument.Parse(msg);
                if (doc.RootElement.TryGetProperty("type", out var t) && t.GetString() == "message")
                    lock (chatLock) chatHistory.Add(doc.RootElement.Clone());
            }
            catch { }
            var bytes = Encoding.UTF8.GetBytes(msg);
            foreach (var kv in chatSockets) if (kv.Key != id) await kv.Value.SendTextBytesAsync(bytes);
        }
    }
    finally { chatSockets.TryRemove(id, out _); }
});

app.Map("/ws", async (HttpContext ctx) =>
{
    if (!ctx.WebSockets.IsWebSocketRequest) { ctx.Response.StatusCode = 400; return; }
    var isLocal = IsLocalHost(ctx);
    var cid = ResolveClientId(ctx);
    using var ws = await ctx.WebSockets.AcceptWebSocketAsync();
    var id = Guid.NewGuid().ToString();
    var lws = new LockedSocket(ws);
    if (!isLocal)
    {
        var st = GetGuestStatus(ctx);
        if (st == "blocked")
        {
            await lws.SendTextBytesAsync(Encoding.UTF8.GetBytes(JsonSerializer.Serialize(new { action = "blocked" })));
            try { await ws.CloseAsync(WebSocketCloseStatus.PolicyViolation, "Blocked", CancellationToken.None); } catch { }
            return;
        }
                if (st == "kicked")
        {
            await lws.SendTextBytesAsync(Encoding.UTF8.GetBytes(JsonSerializer.Serialize(new { action = "kicked" })));
            try { await ws.CloseAsync(WebSocketCloseStatus.PolicyViolation, "Kicked", CancellationToken.None); } catch { }
            return;
        }
        if (st != "approved")
        {
            await lws.SendTextBytesAsync(Encoding.UTF8.GetBytes(JsonSerializer.Serialize(new { action = "approval-required", status = st })));
            try { await ws.CloseAsync(WebSocketCloseStatus.PolicyViolation, "Approval required", CancellationToken.None); } catch { }
            return;
        }
        wsSocketToClientId[id] = cid;
        var ip = ctx.Connection.RemoteIpAddress?.ToString() ?? "";
        var name = ResolvePeerName(ctx);
        var dev = DetectDeviceLabel(ctx.Request.Headers["User-Agent"].ToString());
        var proto = ctx.Request.IsHttps ? "HTTPS" : "HTTP";
        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        connectedGuests.AddOrUpdate(cid,
            _ => new GuestSession(cid, name, ip, dev, proto, nowMs, pausedGuests.ContainsKey(cid)),
            (_, old) => old with { Name = name, Ip = ip, DeviceInfo = dev, Protocol = proto });
    }
    mainSockets[id] = lws;
    if (!isLocal) await BroadcastGuestsAsync();
    else
    {
        var gSnap = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(new
        {
            action = "guests-updated",
            guests = connectedGuests.Values.OrderByDescending(g => g.JoinedAtMs).ToList(),
            pending = pendingJoinRequests.Values.OrderByDescending(p => p.RequestedAtMs).ToList()
        }, wsJsonOpts));
        await lws.SendTextBytesAsync(gSnap);
    }
    foreach (var st in activeTransfers.Values)
    {
        long el = Math.Max(1, st.Watch.ElapsedMilliseconds);
        var snapBytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(new
        {
            action = "transfer-update", id = st.Id, fileName = st.FileName,
            direction = st.IsUpload ? "receive" : "send", peer = st.PeerName,
            loaded = st.Loaded, total = st.Total, speed = (long)(st.Loaded * 1000.0 / el),
            elapsedMs = el, status = "active", notifyStart = false, filePath = st.FinalPath ?? ""
        }));
        await lws.SendTextBytesAsync(snapBytes);
    }
    var buf = new byte[1024];
    try
    {
        while (ws.State == WebSocketState.Open)
        {
            var r = await ws.ReceiveAsync(buf, CancellationToken.None);
            if (r.MessageType == WebSocketMessageType.Close) break;
        }
    }
    finally
    {
        mainSockets.TryRemove(id, out _);
        if (wsSocketToClientId.TryRemove(id, out var removedCid))
        {
            if (!wsSocketToClientId.Values.Contains(removedCid))
            {
                if (connectedGuests.TryRemove(removedCid, out _))
                    _ = BroadcastGuestsAsync();
            }
        }
    }
});

app.Map("/web-rtc", async (HttpContext ctx) =>
{
    if (!ctx.WebSockets.IsWebSocketRequest) { ctx.Response.StatusCode = 400; return; }
    if (!IsLocalHost(ctx) && GetGuestStatus(ctx) != "approved") { ctx.Response.StatusCode = 403; return; }
    using var ws = await ctx.WebSockets.AcceptWebSocketAsync();
    var peerId = Guid.NewGuid().ToString("N")[..8];
    var lws = new LockedSocket(ws);
    rtcSockets[peerId] = lws;
    var buf = new byte[65536];

    if (activeBroadcasterId != null && activeBroadcasterId != peerId && rtcSockets.TryGetValue(activeBroadcasterId, out var bWs))
    {
        await bWs.SendTextBytesAsync(Encoding.UTF8.GetBytes(JsonSerializer.Serialize(new { action = "room-viewer-joined", viewerId = peerId })));
    }

    try
    {
        while (ws.State == WebSocketState.Open)
        {
            var sb = new StringBuilder();
            WebSocketReceiveResult r;
            do
            {
                r = await ws.ReceiveAsync(buf, CancellationToken.None);
                if (r.MessageType == WebSocketMessageType.Close) goto done;
                sb.Append(Encoding.UTF8.GetString(buf, 0, r.Count));
            } while (!r.EndOfMessage);

            Dictionary<string, object?>? parsed;
            try { parsed = JsonSerializer.Deserialize<Dictionary<string, object?>>(sb.ToString()); }
            catch { continue; }
            if (parsed == null) continue;
            string action = parsed.TryGetValue("action", out var a) ? a?.ToString() ?? "" : "";
            string? targetId = parsed.TryGetValue("targetId", out var t) ? t?.ToString() : null;
            parsed["fromId"] = peerId;

            if (action == "room-broadcaster-ready")
            {
                activeBroadcasterId = peerId;
                foreach (var kv in rtcSockets)
                    if (kv.Key != peerId)
                        await lws.SendTextBytesAsync(Encoding.UTF8.GetBytes(JsonSerializer.Serialize(new { action = "room-viewer-joined", viewerId = kv.Key })));
                continue;
            }
            if (action == "browser-stream-stopped" && activeBroadcasterId == peerId) activeBroadcasterId = null;
            if (action is "ready-to-receive" or "room-join")
            {
                if (activeBroadcasterId != null && activeBroadcasterId != peerId && rtcSockets.TryGetValue(activeBroadcasterId, out var hostWs))
                    await hostWs.SendTextBytesAsync(Encoding.UTF8.GetBytes(JsonSerializer.Serialize(new { action = "room-viewer-joined", viewerId = peerId })));
                continue;
            }

            var outBytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(parsed));
            if (!string.IsNullOrEmpty(targetId) && rtcSockets.TryGetValue(targetId, out var dest))
                await dest.SendTextBytesAsync(outBytes);
            else
                foreach (var kv in rtcSockets) if (kv.Key != peerId) await kv.Value.SendTextBytesAsync(outBytes);
        }
    }
    catch { }
done:
    rtcSockets.TryRemove(peerId, out _);
    if (activeBroadcasterId == peerId)
    {
        activeBroadcasterId = null;
        var stopBytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(new { action = "browser-stream-stopped", fromId = peerId }));
        foreach (var kv in rtcSockets) await kv.Value.SendTextBytesAsync(stopBytes);
    }
});

app.MapGet("/shared/vazirmatn.ttf", () =>
    File.Exists(vazirFont) ? Results.File(vazirFont, "font/ttf") : Results.NotFound());

if (Directory.Exists(webDist))
{
    var noCacheOpts = new StaticFileOptions
    {
        FileProvider = new Microsoft.Extensions.FileProviders.PhysicalFileProvider(webDist),
        ServeUnknownFileTypes = true,
        OnPrepareResponse = ctx =>
        {
            ctx.Context.Response.Headers["Cache-Control"] = "no-store, no-cache, must-revalidate, max-age=0";
            ctx.Context.Response.Headers["Pragma"] = "no-cache";
        }
    };
    app.UseStaticFiles(noCacheOpts);
    app.MapFallbackToFile("index.html", noCacheOpts);
}

var lanIp = ResolvePreferredLanIp(settings.SelectedInterfaceIp);
var localUrl = $"http://localhost:{settings.Port}";
void DrawPinnedHeader()
{
    try
    {
        Console.Write("\u001b[?25l\u001b[H");
        Console.WriteLine("============================================================");
        Console.WriteLine($" Sharing Windows Host v14.1 ({settings.HostName})".PadRight(60));
        Console.WriteLine($" Local Window : {localUrl}".PadRight(60));
        Console.WriteLine($" HTTP  LAN    : http://{lanIp}:{settings.Port}".PadRight(60));
        Console.WriteLine((httpsCert != null
            ? $" HTTPS LAN    : https://{lanIp}:{httpsPort} (Mobile Camera)"
            : $" HTTPS OFF    : {httpsError}").PadRight(60));
        Console.WriteLine($" Save Folder  : {settings.UploadDir}".PadRight(60));
        Console.WriteLine($" Guests: {connectedGuests.Count} | Pending: {pendingJoinRequests.Count} | Files: {sharedFiles.Count}".PadRight(60));
        Console.WriteLine("============================================================");
        Console.Write("\u001b[9;999r\u001b[9;1H\u001b[?25h");
    }
    catch
    {
        Console.WriteLine("============================================================");
        Console.WriteLine($" Sharing Windows Host v14.1 ({settings.HostName})");
        Console.WriteLine($" Local Window : {localUrl}");
        Console.WriteLine($" HTTP  LAN    : http://{lanIp}:{settings.Port}");
        Console.WriteLine(httpsCert != null ? $" HTTPS LAN    : https://{lanIp}:{httpsPort}" : $" HTTPS OFF    : {httpsError}");
        Console.WriteLine("============================================================");
    }
}
try { Console.Clear(); } catch { }
DrawPinnedHeader();
_ = Task.Run(async () =>
{
    while (true)
    {
        await Task.Delay(2500);
        try
        {
            Console.Write($"\u001b[s\u001b[7;1H Guests: {connectedGuests.Count} | Pending: {pendingJoinRequests.Count} | Files: {sharedFiles.Count}".PadRight(60) + "\u001b[u");
        }
        catch { }
    }
});

if (RuntimeInformation.IsOSPlatform(OSPlatform.Windows) && !args.Contains("--no-browser"))
    _ = Task.Run(async () => { await Task.Delay(700); TryOpenDesktopAppWindow($"{localUrl}/?v={serverBuildId}"); });

app.Run();
Environment.ExitCode = restartExitCode;

// ==================== HELPERS ====================

static X509Certificate2 LoadOrCreateSelfSignedCert(string pfxPath)
{
    const string pwd = "sharing-local-tls";
    var flags = X509KeyStorageFlags.Exportable | X509KeyStorageFlags.UserKeySet | X509KeyStorageFlags.PersistKeySet;
    if (File.Exists(pfxPath))
    {
        try
        {
            var existing = new X509Certificate2(pfxPath, pwd, flags);
            if (existing.HasPrivateKey && existing.NotAfter > DateTime.UtcNow.AddDays(30)) return existing;
        }
        catch { }
    }
    using var rsa = RSA.Create(2048);
    var req = new CertificateRequest("CN=Sharing Local Host", rsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
    var san = new SubjectAlternativeNameBuilder();
    san.AddDnsName("localhost");
    san.AddIpAddress(IPAddress.Loopback);
    foreach (var nic in GetNetworkInterfacesInfo())
        if (IPAddress.TryParse(nic.Ip, out var ip)) san.AddIpAddress(ip);
    req.CertificateExtensions.Add(san.Build());
    req.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, false));
    req.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature | X509KeyUsageFlags.KeyEncipherment, false));
    req.CertificateExtensions.Add(new X509EnhancedKeyUsageExtension(new OidCollection { new Oid("1.3.6.1.5.5.7.3.1") }, false));
    using var created = req.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddYears(3));
    var pfxBytes = created.Export(X509ContentType.Pfx, pwd);
    try { File.WriteAllBytes(pfxPath, pfxBytes); } catch { }
    return new X509Certificate2(pfxBytes, pwd, flags);
}

static void TryOpenDesktopAppWindow(string url)
{
    string[] candidates =
    {
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86), "Microsoft", "Edge", "Application", "msedge.exe"),
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "Microsoft", "Edge", "Application", "msedge.exe"),
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "Google", "Chrome", "Application", "chrome.exe"),
    };
    foreach (var exe in candidates)
        if (File.Exists(exe)) { Process.Start(new ProcessStartInfo(exe, $"--app={url}") { UseShellExecute = true }); return; }
    Process.Start(new ProcessStartInfo(url) { UseShellExecute = true });
}

static AppSettings LoadSettings(string path)
{
    try { if (File.Exists(path)) { var loaded = JsonSerializer.Deserialize<AppSettings>(File.ReadAllText(path)); if (loaded != null) return loaded; } }
    catch { }
    return new AppSettings();
}
static void SaveSettings(string path, AppSettings s) => File.WriteAllText(path, JsonSerializer.Serialize(s, new JsonSerializerOptions { WriteIndented = true }));
static ConcurrentDictionary<string, bool> LoadApprovedGuests(string path)
{
    var dict = new ConcurrentDictionary<string, bool>();
    try
    {
        if (File.Exists(path))
        {
            var list = JsonSerializer.Deserialize<List<string>>(File.ReadAllText(path));
            if (list != null) foreach (var id in list) dict[id] = true;
        }
    }
    catch { }
    return dict;
}

static void SaveApprovedGuests(string path, ConcurrentDictionary<string, bool> dict)
{
    try { File.WriteAllText(path, JsonSerializer.Serialize(dict.Keys.ToList())); }
    catch { }
}

static List<BlockedGuestItem> LoadBlockedGuests(string path)
{
    try { if (File.Exists(path)) return JsonSerializer.Deserialize<List<BlockedGuestItem>>(File.ReadAllText(path)) ?? new(); }
    catch { }
    return new();
}

static void SaveBlockedGuests(string path, List<BlockedGuestItem> list)
{
    try { File.WriteAllText(path, JsonSerializer.Serialize(list, new JsonSerializerOptions { WriteIndented = true })); }
    catch { }
}

static List<TransferHistoryItem> LoadHistory(string path) { try { if (File.Exists(path)) return JsonSerializer.Deserialize<List<TransferHistoryItem>>(File.ReadAllText(path)) ?? new(); } catch { } return new(); }
static void SaveHistory(string path, List<TransferHistoryItem> items) => File.WriteAllText(path, JsonSerializer.Serialize(items));

static void AddSharedPath(string path, ConcurrentDictionary<string, SharedFileItem> map)
{
    if (File.Exists(path)) { var fi = new FileInfo(path); var id = Guid.NewGuid().ToString(); map[id] = new SharedFileItem(id, fi.Name, fi.FullName, fi.Length); }
    else if (Directory.Exists(path)) foreach (var f in Directory.GetFiles(path)) { var fi = new FileInfo(f); var id = Guid.NewGuid().ToString(); map[id] = new SharedFileItem(id, fi.Name, fi.FullName, fi.Length); }
}

static string GetUniquePath(string dir, string name)
{
    var path = Path.Combine(dir, name); int n = 1;
    var stem = Path.GetFileNameWithoutExtension(name); var ext = Path.GetExtension(name);
    while (File.Exists(path)) path = Path.Combine(dir, $"{stem} ({n++}){ext}");
    return path;
}

static List<NicInfo> GetNetworkInterfacesInfo()
{
    var result = new List<NicInfo>();
    foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
    {
        if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
        var mac = string.Join(":", ni.GetPhysicalAddress().GetAddressBytes().Select(b => b.ToString("X2")));
        foreach (var ua in ni.GetIPProperties().UnicastAddresses)
            if (ua.Address.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(ua.Address))
                result.Add(new NicInfo(ni.Name, ni.Description, ni.NetworkInterfaceType.ToString(), ua.Address.ToString(), ua.IPv4Mask?.ToString() ?? "255.255.255.0", mac));
    }
    return result;
}

static string ResolvePreferredLanIp(string? preferredIp)
{
    var nics = GetNetworkInterfacesInfo();
    if (!string.IsNullOrWhiteSpace(preferredIp) && nics.Any(n => n.Ip == preferredIp)) return preferredIp;
    var wifiOrEth = nics.FirstOrDefault(n => n.Type.Contains("Wireless", StringComparison.OrdinalIgnoreCase) || n.Type.Contains("Ethernet", StringComparison.OrdinalIgnoreCase));
    return wifiOrEth?.Ip ?? nics.FirstOrDefault()?.Ip ?? "127.0.0.1";
}

static async Task<List<DiscoveredDevice>> ScanSubnetForSharingDevicesAsync(string localIp, int port)
{
    var found = new ConcurrentBag<DiscoveredDevice>();
    var parts = localIp.Split('.'); if (parts.Length != 4) return new();
    var prefix = $"{parts[0]}.{parts[1]}.{parts[2]}.";
    using var sem = new SemaphoreSlim(48);
    using var http = new HttpClient { Timeout = TimeSpan.FromMilliseconds(700) };
    var tasks = Enumerable.Range(1, 254).Select(async lastOctet =>
    {
        var ip = prefix + lastOctet;
        await sem.WaitAsync();
        try
        {
            using var tcp = new TcpClient(); using var cts = new CancellationTokenSource(220);
            await tcp.ConnectAsync(ip, port, cts.Token);
            string hostName = ip;
            try
            {
                var json = await http.GetStringAsync($"http://{ip}:{port}/get-app-config");
                using var doc = JsonDocument.Parse(json);
                if (doc.RootElement.TryGetProperty("hostName", out var hn) && !string.IsNullOrWhiteSpace(hn.GetString())) hostName = hn.GetString()!;
            }
            catch { }
            found.Add(new DiscoveredDevice(hostName, ip, port, $"http://{ip}:{port}", ip == localIp));
        }
        catch { }
        finally { sem.Release(); }
    });
    await Task.WhenAll(tasks);
    return found.OrderBy(d => d.Ip).ToList();
}

static List<ArpNeighbor> ReadLanArpNeighbors(string localIp)
{
    var list = new List<ArpNeighbor>();
    var parts = localIp.Split('.');
    if (parts.Length != 4) return list;
    var prefix = $"{parts[0]}.{parts[1]}.{parts[2]}.";
    try
    {
        var psi = new ProcessStartInfo("arp", "-a") { RedirectStandardOutput = true, UseShellExecute = false, CreateNoWindow = true };
        using var proc = Process.Start(psi);
        if (proc == null) return list;
        var output = proc.StandardOutput.ReadToEnd();
        proc.WaitForExit(1500);
        foreach (var line in output.Split('\n'))
        {
            var tokens = line.Trim().Split(new[] { ' ', '\t' }, StringSplitOptions.RemoveEmptyEntries);
            if (tokens.Length >= 3 && tokens[0].StartsWith(prefix, StringComparison.Ordinal))
            {
                var ip = tokens[0];
                var mac = tokens[1];
                if (ip.EndsWith(".255") || ip.EndsWith(".0") || ip == localIp) continue;
                if (mac.Equals("ff-ff-ff-ff-ff-ff", StringComparison.OrdinalIgnoreCase)) continue;
                list.Add(new ArpNeighbor(ip, mac.ToUpperInvariant()));
            }
        }
    }
    catch { }
    return list;
}

static async Task<List<string>> PickWindowsFilesAsync()
{
    if (!RuntimeInformation.IsOSPlatform(OSPlatform.Windows)) return new();
    var script = "Add-Type -AssemblyName System.Windows.Forms; $d = New-Object System.Windows.Forms.OpenFileDialog; $d.Multiselect = $true; if ($d.ShowDialog() -eq 'OK') { $d.FileNames -join \"`n\" }";
    return (await RunPowerShellAsync(script)).Split(new[] { '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries).ToList();
}

static async Task<string?> PickWindowsFolderAsync()
{
    if (!RuntimeInformation.IsOSPlatform(OSPlatform.Windows)) return null;
    var script = "Add-Type -AssemblyName System.Windows.Forms; $d = New-Object System.Windows.Forms.FolderBrowserDialog; if ($d.ShowDialog() -eq 'OK') { $d.SelectedPath }";
    var output = (await RunPowerShellAsync(script)).Trim();
    return string.IsNullOrEmpty(output) ? null : output;
}

static async Task<string> RunPowerShellAsync(string command)
{
    var psi = new ProcessStartInfo("powershell", $"-NoProfile -STA -Command \"{command.Replace("\"", "\\\"")}\"")
    { RedirectStandardOutput = true, UseShellExecute = false, CreateNoWindow = true };
    using var proc = Process.Start(psi); if (proc == null) return "";
    var text = await proc.StandardOutput.ReadToEndAsync(); await proc.WaitForExitAsync(); return text;
}

static string GetMimeType(string name) => Path.GetExtension(name).ToLowerInvariant() switch
{
    ".png" => "image/png", ".jpg" or ".jpeg" => "image/jpeg", ".webp" => "image/webp", ".gif" => "image/gif",
    ".mp4" => "video/mp4", ".webm" => "video/webm", ".mp3" => "audio/mpeg", ".wav" => "audio/wav",
    ".pdf" => "application/pdf", ".apk" => "application/vnd.android.package-archive", _ => "application/octet-stream"
};

class LockedSocket
{
    private readonly WebSocket _ws;
    public WebSocket Socket => _ws;
    private readonly SemaphoreSlim _lock = new(1, 1);
    public LockedSocket(WebSocket ws) => _ws = ws;
    public async Task SendTextBytesAsync(byte[] bytes)
    {
        if (_ws.State != WebSocketState.Open) return;
        await _lock.WaitAsync();
        try
        {
            if (_ws.State == WebSocketState.Open)
                await _ws.SendAsync(bytes, WebSocketMessageType.Text, true, CancellationToken.None);
        }
        catch { }
        finally { _lock.Release(); }
    }
}

class LiveTransferState
{
    public string Id { get; }
    public string FileName { get; }
    public long Total { get; }
    public string PeerName { get; }
    public bool IsUpload { get; }
    public string? PartPath { get; }
    public string? FinalPath { get; set; }
    public long Loaded { get; set; }
    public Stopwatch Watch { get; } = Stopwatch.StartNew();
    public CancellationTokenSource Cts { get; } = new();
    public LiveTransferState(string id, string fileName, long total, string peerName, bool isUpload, string? partPath)
    { Id = id; FileName = fileName; Total = total; PeerName = peerName; IsUpload = isUpload; PartPath = partPath; }
}

class AppSettings
{
    public string HostName { get; set; } = Environment.MachineName;
    public int Port { get; set; } = 2999;
    public string PinCode { get; set; } = "";
    public bool UploadAllowed { get; set; } = true;
    public bool AllowGuestTransferControl { get; set; } = true;
    public bool RequireGuestApproval { get; set; } = false;
    public string UploadDir { get; set; } = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads", "Sharing");
    public string Language { get; set; } = "fa";
    public string UiMode { get; set; } = "dark";
    public string ThemePreset { get; set; } = "midnight-indigo";
    public string CalendarType { get; set; } = "jalali";
    public string SelectedInterfaceIp { get; set; } = "";
    public AppSettings Clone() => (AppSettings)MemberwiseClone();
}

record AppSettingsPatch(string? HostName, int? Port, string? PinCode, bool? UploadAllowed, bool? AllowGuestTransferControl, bool? RequireGuestApproval, string? UploadDir, string? Language, string? UiMode, string? ThemePreset, string? CalendarType, string? SelectedInterfaceIp);
record SharedFileItem(string Uuid, string Name, string FullPath, long Size);
record TransferHistoryItem(string Id, string FileName, string FilePath, long Size, string PeerName, bool IsUpload, long Timestamp, long DurationMs = 0, long AvgSpeedBps = 0);
record NicInfo(string Name, string Description, string Type, string Ip, string Mask, string Mac);
record DiscoveredDevice(string HostName, string Ip, int Port, string Url, bool IsSelf);
record GuestSession(string ClientId, string Name, string Ip, string DeviceInfo, string Protocol, long JoinedAtMs, bool IsPaused = false);
record PendingJoinRequest(string ClientId, string Name, string Ip, string DeviceInfo, string Protocol, long RequestedAtMs);
record ArpNeighbor(string Ip, string Mac);
record BlockedGuestItem(string Id, string ClientId, string Ip, string Name, string DeviceInfo, long BlockedAtMs);

static class NativeConsole
{
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr GetStdHandle(int nStdHandle);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool GetConsoleMode(IntPtr hConsoleHandle, out uint lpMode);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetConsoleMode(IntPtr hConsoleHandle, uint dwMode);

    public static void EnableAnsi()
    {
        if (!RuntimeInformation.IsOSPlatform(OSPlatform.Windows)) return;
        try
        {
            var handle = GetStdHandle(-11);
            if (GetConsoleMode(handle, out uint mode))
                SetConsoleMode(handle, mode | 0x0004);
        }
        catch { }
    }
}
