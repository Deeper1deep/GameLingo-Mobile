package com.gamelingo.mobile.ui.screens

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gamelingo.mobile.R
import com.gamelingo.mobile.data.settings.SettingsConstraints
import com.gamelingo.mobile.ui.components.GlCard
import com.gamelingo.mobile.ui.components.HintText
import com.gamelingo.mobile.ui.components.InfoRow
import com.gamelingo.mobile.ui.components.SectionHeader
import com.gamelingo.mobile.ui.components.SettingsColumn
import com.gamelingo.mobile.ui.components.SliderCard
import com.gamelingo.mobile.ui.components.SwitchCard
import com.gamelingo.mobile.ui.navigation.SettingsViewModel
import com.gamelingo.mobile.ui.theme.GlSpacing

@Composable
fun TranslationSettingsScreen(
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    TranslationSettingsContent(
        settings = settings,
        onArabicMode = viewModel::setArabicTranslationMode,
        onRemoveTerm = viewModel::removeUserGlossaryTerm,
        onAddTerm = viewModel::addUserGlossaryTerm,
        onContextLines = viewModel::setContextLines,
        onShowOriginal = viewModel::setShowOriginalText,
        suggestions = com.gamelingo.mobile.core.context.SuggestionPool
            .suggestions(settings.userGlossaryTerms.map { it.en }),
        onDismissSuggestion = com.gamelingo.mobile.core.context.SuggestionPool::dismiss,
        onCreateProfile = viewModel::createGameProfile,
        onActivateProfile = viewModel::setActiveGameProfile,
        onDeleteProfile = viewModel::deleteGameProfile,
        onSaveProfileNames = viewModel::setGameProfileCharacterNames,
        onAddProfileTerm = viewModel::addGameProfileTerm,
    )
}

/** Stateless body so the screen can be rendered and tested without Hilt. */
@Composable
fun TranslationSettingsContent(
    settings: com.gamelingo.mobile.data.settings.AppSettings,
    onArabicMode: (com.gamelingo.mobile.data.settings.ArabicTranslationMode) -> Unit,
    onRemoveTerm: (String) -> Unit,
    onAddTerm: (String, String, String, String, String) -> Unit,
    onContextLines: (Int) -> Unit,
    onShowOriginal: (Boolean) -> Unit,
    suggestions: List<String> = emptyList(),
    onDismissSuggestion: (String) -> Unit = {},
    onCreateProfile: (String) -> Unit = {},
    onActivateProfile: (String?) -> Unit = {},
    onDeleteProfile: (String) -> Unit = {},
    onSaveProfileNames: (String, String) -> Unit = { _, _ -> },
    onAddProfileTerm: (String, String, String) -> Unit = { _, _, _ -> },
) {
    SettingsColumn {
        SectionHeader(stringResource(R.string.tr_languages_title))
        GlCard {
            // Labels and the scope notice come from the central pair
            // definition, so the UI can never promise a language the
            // engines/OCR do not actually support.
            InfoRow(
                label = stringResource(R.string.tr_source),
                value = com.gamelingo.mobile.translate.TranslationLanguages.CURRENT.sourceLabelAr,
            )
            InfoRow(
                label = stringResource(R.string.tr_target),
                value = com.gamelingo.mobile.translate.TranslationLanguages.CURRENT.targetLabelAr,
            )
            HintText(com.gamelingo.mobile.translate.TranslationLanguages.SCOPE_NOTICE_AR)
        }

        // Arabic style: one persisted choice, applied to every engine and
        // fallback, effective on the next line even mid-session.
        SectionHeader(stringResource(R.string.arabic_style_title))
        GlCard {
            com.gamelingo.mobile.ui.components.SegmentedSelector(
                options = com.gamelingo.mobile.data.settings.ArabicTranslationMode.entries,
                selected = settings.arabicTranslationMode,
                optionLabel = { mode ->
                    stringResource(
                        when (mode) {
                            com.gamelingo.mobile.data.settings.ArabicTranslationMode.MODERN_STANDARD_ARABIC ->
                                R.string.arabic_style_msa_short
                            com.gamelingo.mobile.data.settings.ArabicTranslationMode.EGYPTIAN_ARABIC ->
                                R.string.arabic_style_egy_short
                        },
                    )
                },
                onSelect = onArabicMode,
            )
            HintText(
                text = stringResource(
                    when (settings.arabicTranslationMode) {
                        com.gamelingo.mobile.data.settings.ArabicTranslationMode.MODERN_STANDARD_ARABIC ->
                            R.string.arabic_style_msa_desc
                        com.gamelingo.mobile.data.settings.ArabicTranslationMode.EGYPTIAN_ARABIC ->
                            R.string.arabic_style_egy_desc
                    },
                ),
                modifier = Modifier.padding(top = GlSpacing.md),
            )
        }

        SectionHeader(stringResource(R.string.translation_style_title))
        GlCard {
            InfoRow(
                label = stringResource(R.string.translation_style_title),
                value = stringResource(R.string.tr_style_value),
            )
            HintText(stringResource(R.string.translation_style_hint))
            HintText(stringResource(R.string.tr_style_note))
        }

        // My terms: the user's pinned names and terms. A pinned rendering
        // wins over the bundled dictionary, in both Arabic modes.
        SectionHeader(stringResource(R.string.user_glossary_title))
        GlCard {
            var editing by remember { mutableStateOf<com.gamelingo.mobile.data.settings.UserGlossaryTerm?>(null) }
            if (settings.userGlossaryTerms.isEmpty()) {
                HintText(stringResource(R.string.user_glossary_empty))
            } else {
                settings.userGlossaryTerms.forEach { term ->
                    androidx.compose.foundation.layout.Row(
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${term.en} = ${term.ar}",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { editing = term }) {
                            Text(stringResource(R.string.user_glossary_edit))
                        }
                        TextButton(onClick = { onRemoveTerm(term.en) }) {
                            Text(stringResource(R.string.user_glossary_remove))
                        }
                    }
                }
            }
            var newEn by remember { mutableStateOf("") }
            var newAr by remember { mutableStateOf("") }
            var newGame by remember { mutableStateOf("") }
            var newPron by remember { mutableStateOf("") }
            var newNote by remember { mutableStateOf("") }
            editing?.let { t ->
                newEn = t.en; newAr = t.ar; newGame = t.game; newPron = t.pronunciation; newNote = t.note
                editing = null
            }
            if (suggestions.isNotEmpty()) {
                HintText(stringResource(R.string.user_glossary_suggest_hint), modifier = Modifier.padding(top = GlSpacing.md))
                suggestions.forEach { term ->
                    androidx.compose.foundation.layout.Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    ) {
                        Text(text = term, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        TextButton(onClick = { newEn = term }) { Text(stringResource(R.string.user_glossary_suggest_use)) }
                        TextButton(onClick = { onDismissSuggestion(term) }) { Text(stringResource(R.string.user_glossary_suggest_dismiss)) }
                    }
                }
            }
            OutlinedTextField(
                value = newEn,
                onValueChange = { newEn = it },
                label = { Text(stringResource(R.string.user_glossary_en_hint)) },
                singleLine = true,
                modifier = Modifier.padding(top = GlSpacing.md),
            )
            OutlinedTextField(
                value = newAr,
                onValueChange = { newAr = it },
                label = { Text(stringResource(R.string.user_glossary_ar_hint)) },
                singleLine = true,
                modifier = Modifier.padding(top = GlSpacing.sm),
            )
            OutlinedTextField(
                value = newGame,
                onValueChange = { newGame = it },
                label = { Text(stringResource(R.string.user_glossary_game_hint)) },
                singleLine = true,
                modifier = Modifier.padding(top = GlSpacing.sm),
            )
            OutlinedTextField(
                value = newPron,
                onValueChange = { newPron = it },
                label = { Text(stringResource(R.string.user_glossary_pron_hint)) },
                singleLine = true,
                modifier = Modifier.padding(top = GlSpacing.sm),
            )
            OutlinedTextField(
                value = newNote,
                onValueChange = { newNote = it },
                label = { Text(stringResource(R.string.user_glossary_note_hint)) },
                modifier = Modifier.padding(top = GlSpacing.sm),
            )
            TextButton(
                onClick = {
                    onAddTerm(newEn, newAr, newGame, newPron, newNote)
                    newEn = ""
                    newAr = ""
                    newGame = ""
                    newPron = ""
                    newNote = ""
                },
                enabled = newEn.isNotBlank() && newAr.isNotBlank(),
                modifier = Modifier.padding(top = GlSpacing.sm),
            ) {
                Text(stringResource(R.string.user_glossary_add))
            }
        }

        // Per-game profiles: manual switching (no usage-access permission),
        // last used remembered. Profile overrides win over globals.
        SectionHeader(stringResource(R.string.game_profiles_title))
        GlCard {
            HintText(stringResource(R.string.game_profiles_hint))
            if (settings.gameProfiles.isEmpty()) {
                HintText(stringResource(R.string.game_profiles_none))
            }
            settings.gameProfiles.forEach { profile ->
              androidx.compose.runtime.key(profile.id) {
                val isActive = profile.id == settings.activeGameProfileId
                androidx.compose.foundation.layout.Row(
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    modifier = Modifier.padding(top = GlSpacing.sm),
                ) {
                    Text(
                        text = if (isActive) {
                            "${profile.name} · ${stringResource(R.string.game_profile_active)}"
                        } else {
                            profile.name
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    if (!isActive) {
                        TextButton(onClick = { onActivateProfile(profile.id) }) {
                            Text(stringResource(R.string.game_profile_activate))
                        }
                    }
                    TextButton(onClick = { onDeleteProfile(profile.id) }) {
                        Text(stringResource(R.string.game_profile_delete))
                    }
                }
                HintText(
                    stringResource(
                        R.string.game_profile_summary_fmt,
                        profile.glossaryTerms.size,
                        profile.characterNames.size,
                    ),
                )
                if (isActive) {
                    var namesCsv by remember(profile.id) {
                        mutableStateOf(profile.characterNames.joinToString(", "))
                    }
                    OutlinedTextField(
                        value = namesCsv,
                        onValueChange = { namesCsv = it },
                        label = { Text(stringResource(R.string.game_profile_names_hint)) },
                        modifier = Modifier.padding(top = GlSpacing.sm),
                    )
                    TextButton(onClick = { onSaveProfileNames(profile.id, namesCsv) }) {
                        Text(stringResource(R.string.game_profile_save_names))
                    }
                    var termEn by remember(profile.id) { mutableStateOf("") }
                    var termAr by remember(profile.id) { mutableStateOf("") }
                    OutlinedTextField(
                        value = termEn,
                        onValueChange = { termEn = it },
                        label = { Text(stringResource(R.string.game_profile_term_en_hint)) },
                        singleLine = true,
                        modifier = Modifier.padding(top = GlSpacing.sm),
                    )
                    OutlinedTextField(
                        value = termAr,
                        onValueChange = { termAr = it },
                        label = { Text(stringResource(R.string.game_profile_term_ar_hint)) },
                        singleLine = true,
                        modifier = Modifier.padding(top = GlSpacing.sm),
                    )
                    TextButton(
                        onClick = {
                            onAddProfileTerm(profile.id, termEn, termAr)
                            termEn = ""
                            termAr = ""
                        },
                        enabled = termEn.isNotBlank() && termAr.isNotBlank(),
                    ) {
                        Text(stringResource(R.string.game_profile_add_term))
                    }
                }
              }
            }
            if (settings.activeGameProfileId != null) {
                TextButton(onClick = { onActivateProfile(null) }) {
                    Text(stringResource(R.string.game_profile_deactivate))
                }
            }
            var newProfileName by remember { mutableStateOf("") }
            OutlinedTextField(
                value = newProfileName,
                onValueChange = { newProfileName = it },
                label = { Text(stringResource(R.string.game_profile_name_hint)) },
                singleLine = true,
                modifier = Modifier.padding(top = GlSpacing.md),
            )
            TextButton(
                onClick = {
                    onCreateProfile(newProfileName)
                    newProfileName = ""
                },
                enabled = newProfileName.isNotBlank(),
            ) {
                Text(stringResource(R.string.game_profile_create))
            }
        }

        SwitchCard(
            title = stringResource(R.string.tr_context_title),
            subtitle = stringResource(R.string.tr_context_sub),
            checked = settings.contextLines > 0,
            onCheckedChange = { enabled ->
                onContextLines(
                    if (enabled) SettingsConstraints.DEFAULT_CONTEXT_LINES else 0,
                )
            },
        )
        if (settings.contextLines > 0) {
            SliderCard(
                title = stringResource(R.string.ai_context_lines),
                valueLabel = stringResource(R.string.ai_context_lines_value, settings.contextLines),
                value = settings.contextLines.toFloat(),
                valueRange = 1f..SettingsConstraints.MAX_CONTEXT_LINES.toFloat(),
                onValueChange = { onContextLines(it.toInt()) },
                subtitle = stringResource(R.string.ai_context_hint),
            )
            TextButton(onClick = { com.gamelingo.mobile.core.session.TranslationSessionBus.requestContextReset() }) {
                Text(stringResource(R.string.tr_context_reset))
            }
        }

        SwitchCard(
            title = stringResource(R.string.translation_show_original),
            checked = settings.showOriginalText,
            onCheckedChange = onShowOriginal,
        )
    }
}
