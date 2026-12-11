package com.camoron.feature.settings

import androidx.activity.compose.BackHandler
import androidx.annotation.RawRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.camoron.core.designsystem.Motion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Settings > Open-source notices: every library, AI model and data set Camoron ships, with its
 * licence. [noticesRes] is the build-generated aboutlibraries.json (it lives in the app module).
 * Tapping an entry opens its full licence text on the same screen; back returns to the list.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OpenSourceNoticesScreen(@RawRes noticesRes: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val notices by produceState<List<Notice>?>(initialValue = null, noticesRes) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                context.resources.openRawResource(noticesRes).bufferedReader().use { OpenSourceNotices.parse(it.readText()) }
            }.getOrDefault(emptyList())
        }
    }
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    val open = notices?.firstOrNull { it.id == openId }
    BackHandler(enabled = open != null) { openId = null }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(open?.name ?: stringResource(R.string.oss_notices)) },
                navigationIcon = {
                    IconButton(onClick = { if (open != null) openId = null else onBack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
                    }
                },
            )
        },
    ) { padding ->
        AnimatedContent(
            targetState = open,
            transitionSpec = { fadeIn(Motion.standard()) togetherWith fadeOut(Motion.quick()) },
            contentKey = { it?.id },
            label = "notices",
            modifier = Modifier.padding(padding),
        ) { notice ->
            if (notice == null) {
                NoticeList(notices.orEmpty(), onOpen = { openId = it.id })
            } else {
                NoticeDetail(notice)
            }
        }
    }
}

@Composable
private fun NoticeList(notices: List<Notice>, onOpen: (Notice) -> Unit) {
    val (models, libraries) = notices.partition { it.isModelOrData }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Text(
                stringResource(R.string.oss_notices_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        if (models.isNotEmpty()) {
            item { NoticeHeader(R.string.oss_models_and_data) }
            items(models, key = { it.id }) { NoticeRow(it, onOpen) }
        }
        if (libraries.isNotEmpty()) {
            item { NoticeHeader(R.string.oss_libraries) }
            items(libraries, key = { it.id }) { NoticeRow(it, onOpen) }
        }
    }
}

@Composable
private fun NoticeHeader(title: Int) {
    Text(
        stringResource(title),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

@Composable
private fun NoticeRow(notice: Notice, onOpen: (Notice) -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable { onOpen(notice) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(notice.name, style = MaterialTheme.typography.titleMedium)
        Text(
            listOf(notice.version, notice.licences.joinToString { it.name })
                .filter { it.isNotBlank() }
                .joinToString(" · "),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun NoticeDetail(notice: Notice) {
    val uriHandler = LocalUriHandler.current
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        if (notice.version.isNotBlank()) {
            Text(notice.version, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (notice.description.isNotBlank()) {
            Text(notice.description, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
        }
        notice.website?.let { url ->
            Text(
                url,
                style = MaterialTheme.typography.bodyMedium.copy(textDecoration = TextDecoration.Underline),
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(top = 8.dp)
                    .clickable { runCatching { uriHandler.openUri(url) } },
            )
        }
        notice.licences.forEach { licence ->
            HorizontalDivider(Modifier.padding(vertical = 16.dp))
            Text(licence.name, style = MaterialTheme.typography.titleMedium)
            val text = licence.text
            val url = licence.url
            if (text != null) {
                SelectionContainer {
                    Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
                }
            } else if (url != null) {
                Text(
                    url,
                    style = MaterialTheme.typography.bodyMedium.copy(textDecoration = TextDecoration.Underline),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .clickable { runCatching { uriHandler.openUri(url) } },
                )
            }
        }
    }
}
