package app.tellyho.player

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val sectionIcons = mapOf(
    Section.Home to Icons.Outlined.Home, Section.Guide to Icons.Outlined.GridView,
    Section.Live to Icons.Outlined.LiveTv,
    Section.Discover to Icons.Outlined.Explore, Section.Movies to Icons.Outlined.Movie, Section.Series to Icons.Outlined.Tv,
    Section.Search to Icons.Outlined.Search, Section.Offline to Icons.Outlined.OfflinePin,
    Section.MyList to Icons.Outlined.BookmarkBorder, Section.Settings to Icons.Outlined.Settings
)
private val phoneDestinations = listOf(Section.Home, Section.Guide, Section.Offline, Section.Movies, Section.Series)
internal val railDestinations = Section.entries.filter {
    it != Section.Settings && (!BuildConfig.IS_FIRE_TV || it != Section.Discover && it != Section.Live)
}

@Composable internal fun PhoneNavigation(section: Section, navigate: (Section) -> Unit) {
    Row(Modifier.fillMaxWidth().background(Panel).semantics { contentDescription = "Main navigation" }
        .padding(horizontal = 6.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        phoneDestinations.forEach { destination ->
            val selected = destination == section || (destination == Section.Home && (section == Section.MyList || section == Section.Discover)) ||
                (destination == Section.Guide && section == Section.Live)
            val label = when (destination) { Section.Guide -> "Guide"; Section.Movies -> "Films"; else -> destination.title }
            val tint by animateColorAsState(if (selected) Mint else Muted, label = "Tab tint")
            val fill by animateColorAsState(if (selected) Selection else Color.Transparent, label = "Tab selection")
            Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(fill)
                .then(if (selected) Modifier.border(1.dp, Mint.copy(alpha = .22f), RoundedCornerShape(14.dp)) else Modifier)
                .selectable(selected, role = Role.Tab) { navigate(destination) }.heightIn(min = 56.dp).padding(vertical = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Icon(sectionIcons.getValue(destination), destination.title, tint = tint, modifier = Modifier.size(23.dp))
                Text(label, color = tint, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
            }
        }
    }
}

@Composable internal fun Wordmark(modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier) {
        val fontScale = androidx.compose.ui.platform.LocalDensity.current.fontScale
        val fits = maxWidth >= (91 * fontScale).dp
        val showIcon = !fits || maxWidth >= (134 * fontScale.coerceAtLeast(1f)).dp
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (showIcon) {
                Icon(painterResource(R.drawable.ic_telly_ho_foreground), if (fits) null else "Telly Ho!",
                    tint = Color.Unspecified, modifier = Modifier.size(41.dp))
            }
            if (fits) Text(buildAnnotatedString {
                append("Telly")
                withStyle(SpanStyle(color = Mint)) { append(" Ho!") }
            }, fontWeight = FontWeight.Bold, letterSpacing = (-.8).sp, fontSize = 23.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable internal fun LibraryHeader(state: LibraryState, phone: Boolean, expanded: Boolean, navigate: (Section) -> Unit, reminders: () -> Unit) {
    val section = state.section
    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically) {
        if (section == Section.Guide || section == Section.Live) {
            Text(if (section == Section.Guide) "TV guide" else "Channels", fontSize = 22.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!BuildConfig.IS_FIRE_TV) SmallIcon(if (section == Section.Guide) Icons.Outlined.LiveTv else Icons.Outlined.GridView,
                if (section == Section.Guide) Section.Live.title else "Open TV guide") { navigate(if (section == Section.Guide) Section.Live else Section.Guide) }
        } else if (phone || !expanded && section == Section.Home) Wordmark(Modifier.weight(1f))
        else Spacer(Modifier.weight(1f))
        if (phone) {
            if (section == Section.Home && state.sources.isNotEmpty()) {
                SmallIcon(Icons.Outlined.BookmarkBorder, "My list", tint = Foreground) { navigate(Section.MyList) }
            }
            if (section != Section.Guide) SmallIcon(Icons.Outlined.Search, "Search", tint = if (section == Section.Search) Mint else Foreground) { navigate(Section.Search) }
        }
        BadgedBox(badge = { if (state.reminders.isNotEmpty()) Badge(Modifier.offset(x = (-10).dp, y = 8.dp), containerColor = Mint, contentColor = Background) { Text(state.reminders.size.toString()) } }) {
            SmallIcon(Icons.Outlined.NotificationsNone, "Programme reminders", tint = Foreground, action = reminders)
        }
        if (phone && section != Section.Guide && section != Section.Live) SmallIcon(Icons.Outlined.Tune, "Settings", tint = if (section == Section.Settings) Mint else Foreground) { navigate(Section.Settings) }
    }
}
