package app.tellyho.player

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException

private val plexImages = Semaphore(4)

@Composable internal fun PlexArtwork(url: String, title: String, modifier: Modifier = Modifier) {
    val app = LocalContext.current.applicationContext as? TellyHoApplication ?: return
    val poster by produceState<android.graphics.Bitmap?>(null, url) {
        value = null
        value = try {
            plexImages.withPermit { withContext(Dispatchers.IO) { app.repository.plex.artwork(url) } }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
    }
    poster?.let { Image(it.asImageBitmap(), title, modifier, contentScale = ContentScale.Crop) }
        ?: Box(modifier.background(Tile), contentAlignment = Alignment.Center) { PosterFallback(title) }
}

@Composable internal fun PlexProfileChoices(
    profiles: List<PlexProfile>, activeId: String?, pending: Boolean,
    error: String, clearError: () -> Unit,
    choose: (PlexProfile, String) -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    var locked by remember(profiles) { mutableStateOf<PlexProfile?>(null) }
    // Never persist PINs in saved state, preferences, logs or the provider connection.
    var digits by remember(locked) { mutableStateOf("") }
    val selected = locked
    if (selected == null) {
        Text("Who’s watching?", fontSize = 20.sp, fontWeight = FontWeight.Bold)
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
        profiles.forEach { profile ->
            val active = activeId == profile.id
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                .background(if (active) Selection else Tile).fireTvFocus()
                .clickable(enabled = !pending, role = Role.Button) {
                    clearError()
                    if (profile.locked) locked = profile else choose(profile, "")
                }.heightIn(min = 58.dp).padding(horizontal = 14.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Outlined.PersonOutline, null, tint = if (active) Mint else PlexGold)
                Column(Modifier.weight(1f)) {
                    Text(profile.name.ifBlank { "My Plex account" }, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val kind = when { profile.admin -> "Home admin"; profile.managed -> "Managed profile"; else -> "Plex account" }
                    Text(if (active) "$kind · Current" else kind, fontSize = 12.sp, color = Muted)
                }
                if (profile.locked) Icon(Icons.Outlined.Lock, "PIN required", tint = Muted, modifier = Modifier.size(19.dp))
                else Icon(Icons.Outlined.ChevronRight, null, tint = Muted)
            }
        }
    } else {
        Text("Unlock ${selected.name}", fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text("Enter the four-digit PIN for this Plex Home profile.", color = Muted, fontSize = 14.sp)
        LibraryTextField(digits, { value ->
            if (!pending) {
                clearError()
                digits = value.filter { it in '0'..'9' }.take(4)
            }
        }, label = { Text("Plex PIN") }, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            visualTransformation = PasswordVisualTransformation())
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
        Button(onClick = {
            keyboard?.hide()
            val submitted = digits
            digits = ""
            choose(selected, submitted)
        }, enabled = !pending && digits.length == 4, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).fireTvFocus()) {
            Text("Unlock profile")
        }
        TextButton(enabled = !pending, onClick = { clearError(); locked = null }, modifier = Modifier.fireTvFocus()) { Text("Choose another profile") }
    }
}

@Composable internal fun PlexSignIn(dismiss: () -> Unit, save: (String, String, String, Connection, () -> Unit) -> Unit,
                                   hidden: Boolean = false, existingId: String? = null, existingConnection: Connection? = null,
                                   transport: PlexTransport = PlexTransport()) {
    val context = LocalContext.current
    val repository = (context.applicationContext as TellyHoApplication).repository
    val previous = remember(existingConnection) { existingConnection?.let { PlexLink.read(it) } }
    var client by remember { mutableStateOf(previous?.account?.access?.client ?: newId()) }
    val cloud = remember(client) { PlexCloud(client, transport) }
    var approved by remember { mutableStateOf<PlexAccount?>(null) }
    var profiles by remember { mutableStateOf(emptyList<PlexProfile>()) }
    var checking by remember { mutableStateOf(previous != null) }
    var conflict by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf<PlexPin?>(null) }
    var manual by remember { mutableStateOf(BuildConfig.IS_FIRE_TV) }
    var account by remember { mutableStateOf<PlexAccount?>(null) }
    var servers by remember { mutableStateOf(emptyList<PlexServer>()) }
    var chosen by remember { mutableStateOf<PlexServer?>(null) }
    var libraries by remember { mutableStateOf(emptyList<PlexLibrary>()) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    val scope = rememberCoroutineScope()

    fun attempt(action: suspend () -> Unit) {
        if (pending.isNotEmpty()) return
        error = ""
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                error = when {
                    failure is PlexFailure && failure.status == 404 && pin != null -> "This code expired. Start again for a new code."
                    failure is PlexFailure -> failure.userMessage
                    failure is IOException -> "Couldn’t reach Plex. Check your connection and try again."
                    else -> "Plex couldn’t complete this step. Try again."
                }
                pin = null
            } finally { pending = "" }
        }
    }
    fun openBrowser(value: PlexPin) {
        try { context.startActivity(Intent(Intent.ACTION_VIEW, value.browserUri(client))) }
        catch (_: Exception) { error = "Unable to open a browser. Close this window and choose Use a code." }
    }
    suspend fun loadServers(user: PlexAccount) {
        pending = "Finding your servers…"
        val discovered = withContext(Dispatchers.IO) { cloud.servers(user) }
        if (discovered.isEmpty()) throw PlexFailure("No secure Plex servers found. Check that a library is shared with this account and secure connections are available.")
        servers = discovered
    }
    suspend fun listProfiles(user: PlexAccount) {
        pending = "Loading Plex profiles…"
        profiles = withContext(Dispatchers.IO) { cloud.profiles(user) }
        approved = user
        account = null
        servers = emptyList()
        chosen = null
        selected = emptySet()
        error = ""
    }
    LaunchedEffect(existingId) {
        conflict = withContext(Dispatchers.IO) { repository.store.sources().any { it.type == "plex" && it.id != existingId } }
        checking = false
        if (previous != null && !conflict) attempt {
            pending = "Checking your Plex account…"
            val user = withContext(Dispatchers.IO) { cloud.account(previous.account.access) }
            if (user.id != previous.account.id) throw PlexFailure(PlexSignInAgain)
            listProfiles(user)
        }
    }
    fun begin(useCode: Boolean) = attempt {
        manual = useCode
        pending = "Getting a secure code…"
        val challenge = withContext(Dispatchers.IO) { cloud.pin(useCode) }
        pin = challenge
        if (!useCode) openBrowser(challenge)
        pending = "Waiting for approval…"
        val deadline = android.os.SystemClock.elapsedRealtime() + challenge.lifetime * 1000L
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            delay(1500)
            val user = withContext(Dispatchers.IO) { cloud.poll(challenge) } ?: continue
            pin = null
            listProfiles(user)
            return@attempt
        }
        throw PlexFailure("This code expired. Start again for a new code.")
    }
    fun choose(server: PlexServer) = attempt {
        pending = "Checking libraries…"
        val shared = withContext(Dispatchers.IO) { PlexSession.connect(server, transport).libraries() }
        if (shared.isEmpty()) throw PlexFailure("No films or TV libraries are shared with this account on this server.")
        chosen = server
        libraries = shared
        val all = shared.map { it.id }.toSet()
        selected = if (previous != null && previous.account.id == account?.id && previous.server.id == server.id)
            previous.sections.intersect(all) else all
    }

    if (hidden) return
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(Modifier.widthIn(max = 520.dp).fillMaxWidth().imePadding().padding(16.dp), shape = RoundedCornerShape(22.dp), color = Panel) {
            val scroll = rememberScrollState()
            LaunchedEffect(approved, account, chosen, pin) { scroll.scrollTo(0) }
            Column(Modifier.verticalScroll(scroll).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.PlayArrow, null, tint = Color(0xFFE5A00D), modifier = Modifier.size(28.dp))
                    Text(if (previous != null) "Switch Plex user" else "Connect Plex", fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    SmallIcon(Icons.Outlined.Close, "Close Plex setup") { dismiss() }
                }
                val signedIn = approved
                val user = account
                val challenge = pin
                val server = chosen
                when {
                    checking -> CircularProgressIndicator(Modifier.size(26.dp))
                    conflict -> Text("Plex is already connected. Choose Switch user under Providers.")
                    challenge != null -> {
                        if (manual) {
                            Text("Visit plex.tv/link on another device and enter this code.", fontSize = 15.sp)
                            Text(challenge.code, color = Mint, fontSize = 34.sp, letterSpacing = 6.sp, fontWeight = FontWeight.Bold)
                        } else {
                            Text("Approve Telly Ho! in your browser, then return here.", fontSize = 15.sp)
                            OutlinedButton(onClick = { openBrowser(challenge) }, modifier = Modifier.fireTvFocus()) { Text("Reopen Plex") }
                        }
                    }
                    signedIn == null && pending.isNotEmpty() -> Unit
                    signedIn == null -> {
                        Text("Sign in with your own Plex account. If you use Plex Home, choose your profile after approval.", color = Muted)
                        if (!BuildConfig.IS_FIRE_TV) Button(onClick = { begin(false) }, enabled = pending.isEmpty(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).fireTvFocus()) { Text("Continue with Plex") }
                        OutlinedButton(onClick = { begin(true) }, enabled = pending.isEmpty(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).fireTvFocus()) { Text("Use a code") }
                        Text("Plex handles sign-in. Telly Ho! stores your connection encrypted on this device.", color = Muted, fontSize = 12.sp)
                    }
                    user == null -> {
                        PlexProfileChoices(profiles, previous?.account?.id, pending.isNotEmpty(), error, { error = "" }) { profile, digits ->
                            attempt {
                                pending = "Checking profile…"
                                val viewer = withContext(Dispatchers.IO) { cloud.selectProfile(signedIn, profile, digits) }
                                account = viewer
                                loadServers(viewer)
                            }
                        }
                        TextButton(enabled = pending.isEmpty(), onClick = {
                            approved = null
                            profiles = emptyList()
                            client = newId()
                            error = ""
                        }, modifier = Modifier.fireTvFocus()) { Text("Use another Plex account") }
                    }
                    server == null -> {
                        Text("Choose a server", fontWeight = FontWeight.SemiBold)
                        if (user.name.isNotBlank()) Text("Signed in as " + user.name, color = Muted, fontSize = 13.sp)
                        servers.forEach { choice ->
                            OutlinedButton(onClick = { choose(choice) }, enabled = pending.isEmpty(),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).fireTvFocus()) { Text(choice.name) }
                        }
                        TextButton(onClick = { account = null; servers = emptyList(); error = "" },
                            enabled = pending.isEmpty(), modifier = Modifier.fireTvFocus()) { Text("Change profile") }
                        if (servers.isEmpty() && pending.isEmpty()) {
                            OutlinedButton(onClick = { attempt { loadServers(user) } }, modifier = Modifier.fireTvFocus()) { Text("Try again") }
                        }
                    }
                    else -> {
                        val replacing = previous != null && (previous.account.id != user.id || previous.server.id != server.id)
                        Text(user.name + " · " + server.name, fontWeight = FontWeight.SemiBold)
                        Text("Select libraries", color = Muted, fontSize = 13.sp)
                        libraries.forEach { section ->
                            val checked = section.id in selected
                            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).border(1.dp, if (checked) Mint else Line, RoundedCornerShape(12.dp))
                                .fireTvFocus().toggleable(checked, role = Role.Checkbox) {
                                    selected = if (checked) selected - section.id else selected + section.id
                                }.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(section.name, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                Checkbox(checked, onCheckedChange = null)
                            }
                        }
                        if (replacing) Text("Switching removes the previous Plex library, downloads and local progress from this device. IPTV and the Plex server stay unchanged.",
                            color = PlexGold, fontSize = 13.sp, lineHeight = 18.sp)
                        Button(onClick = {
                            val link = PlexLink(user, server, selected)
                            save(existingId ?: newId(), server.name, "plex", link.connection(), dismiss)
                        }, enabled = selected.isNotEmpty(), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).fireTvFocus()) { Text(when { replacing -> "Switch and remove old copies"; previous != null -> "Save & refresh"; else -> "Add to my library" }) }
                        TextButton(onClick = { chosen = null; error = "" }, modifier = Modifier.fireTvFocus()) { Text("Change server") }
                    }
                }
                if (pending.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(pending, fontSize = 13.sp, color = Muted, modifier = Modifier.padding(start = 10.dp))
                }
                if (error.isNotEmpty() && (signedIn == null || user != null)) {
                    Text(error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                }
            }
        }
    }
}
