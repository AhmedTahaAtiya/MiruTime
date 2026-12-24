package dev.mirutime.app.features.settings.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import dev.mirutime.app.R
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.translator.OPENAI_COMPAT_MAX_EXTRA_BODY_CHARS
import dev.mirutime.translator.OPENAI_COMPAT_MAX_HEADERS_CHARS
import dev.mirutime.translator.OPENAI_COMPAT_MAX_RESPONSE_PATH_CHARS
import dev.mirutime.translator.OpenAiCompatibleValidationError
import dev.mirutime.translator.OpenAiCompatibleValidationException
import dev.mirutime.translator.OpenAiResponseFormat
import dev.mirutime.translator.validateCustomHeaders
import dev.mirutime.translator.validateExtraBodyJson
import dev.mirutime.translator.validateResponsePath
import dev.mirutime.uikit.AppBottomSheet
import dev.mirutime.uikit.MiruSpace
import dev.mirutime.uikit.MiruTextField
import dev.mirutime.uikit.SettingsRadioRow
import dev.mirutime.uikit.SheetHeaderAction
import dev.mirutime.uikit.SheetSection

private val AsciiNoAutoCorrect = KeyboardOptions(
    autoCorrectEnabled = false,
    keyboardType = KeyboardType.Ascii,
)

internal fun parseResponseFormatOption(raw: String): OpenAiResponseFormat =
    when (raw.trim().lowercase()) {
        "json_schema" -> OpenAiResponseFormat.JSON_SCHEMA
        "off" -> OpenAiResponseFormat.OFF
        else -> OpenAiResponseFormat.JSON_OBJECT
    }

private fun OpenAiResponseFormat.toSettingValue(): String = when (this) {
    OpenAiResponseFormat.JSON_OBJECT -> ""
    OpenAiResponseFormat.JSON_SCHEMA -> "json_schema"
    OpenAiResponseFormat.OFF -> "off"
}

@Composable
private fun validationErrorText(error: Throwable?): String? {
    val ex = error as? OpenAiCompatibleValidationException ?: return error?.message
    val arg = ex.arg.orEmpty()
    return when (ex.code) {
        OpenAiCompatibleValidationError.EXTRA_BODY_TOO_LONG ->
            stringResource(R.string.st_tr_val_extra_body_too_long_fmt, arg)
        OpenAiCompatibleValidationError.EXTRA_BODY_INVALID_JSON ->
            stringResource(R.string.st_tr_val_extra_body_invalid_json)
        OpenAiCompatibleValidationError.EXTRA_BODY_NOT_OBJECT ->
            stringResource(R.string.st_tr_val_extra_body_not_object)
        OpenAiCompatibleValidationError.EXTRA_BODY_PROTECTED_FIELD ->
            stringResource(R.string.st_tr_val_extra_body_protected_fmt, arg)
        OpenAiCompatibleValidationError.HEADERS_TOO_LONG ->
            stringResource(R.string.st_tr_val_headers_too_long_fmt, arg)
        OpenAiCompatibleValidationError.HEADER_FORMAT ->
            stringResource(R.string.st_tr_val_header_format_fmt, arg)
        OpenAiCompatibleValidationError.HEADER_INVALID_NAME ->
            stringResource(R.string.st_tr_val_header_invalid_name_fmt, arg)
        OpenAiCompatibleValidationError.HEADER_FORBIDDEN ->
            stringResource(R.string.st_tr_val_header_forbidden_fmt, arg)
        OpenAiCompatibleValidationError.HEADER_DUPLICATE ->
            stringResource(R.string.st_tr_val_header_duplicate_fmt, arg)
        OpenAiCompatibleValidationError.HEADER_NON_ASCII ->
            stringResource(R.string.st_tr_val_header_non_ascii_fmt, arg)
        OpenAiCompatibleValidationError.PATH_TOO_LONG ->
            stringResource(R.string.st_tr_val_path_too_long_fmt, arg)
        OpenAiCompatibleValidationError.PATH_INVALID_INDEX ->
            stringResource(R.string.st_tr_val_path_invalid_index_fmt, arg)
        OpenAiCompatibleValidationError.PATH_INVALID_SYNTAX ->
            stringResource(R.string.st_tr_val_path_invalid_syntax)
    }
}

@Composable
internal fun OpenAiCompatibleApiParamsSheet(onClose: () -> Unit) {
    val s = AppSettings
    var format by remember { mutableStateOf(parseResponseFormatOption(s.openAiCompatibleResponseFormat)) }
    var headers by remember { mutableStateOf(s.openAiCompatibleHeaders) }
    var extraBody by remember { mutableStateOf(s.openAiCompatibleExtraBody) }
    var responsePath by remember { mutableStateOf(s.openAiCompatibleResponsePath) }

    val headersErr = remember(headers) { validateCustomHeaders(headers).exceptionOrNull() }
    val bodyErr = remember(extraBody) { validateExtraBodyJson(extraBody).exceptionOrNull() }
    val pathErr = remember(responsePath) { validateResponsePath(responsePath).exceptionOrNull() }
    val valid = headersErr == null && bodyErr == null && pathErr == null

    AppBottomSheet(
        title = stringResource(R.string.st_tr_api_params),
        description = stringResource(R.string.st_tr_api_params_sheet_desc),
        onClose = onClose,
        doneLabel = stringResource(R.string.st_apply),
        doneEnabled = valid,
        onDone = {
            s.openAiCompatibleResponseFormat = format.toSettingValue()
            s.openAiCompatibleHeaders = headers.trim()
            s.openAiCompatibleExtraBody = extraBody.trim()
            s.openAiCompatibleResponsePath = responsePath.trim()
            onClose()
        },
        headerAction = {
            SheetHeaderAction(
                label = stringResource(R.string.st_tr_reset),
                enabled = format != OpenAiResponseFormat.JSON_OBJECT ||
                    headers.isNotEmpty() ||
                    extraBody.isNotEmpty() ||
                    responsePath.isNotEmpty(),
                onClick = {
                    format = OpenAiResponseFormat.JSON_OBJECT
                    headers = ""
                    extraBody = ""
                    responsePath = ""
                },
            )
        },
    ) {
        val formatSummary = stringResource(
            when (format) {
                OpenAiResponseFormat.JSON_SCHEMA -> R.string.st_tr_format_json_schema
                OpenAiResponseFormat.OFF -> R.string.st_tr_format_off
                OpenAiResponseFormat.JSON_OBJECT -> R.string.st_tr_format_json_object
            },
        )
        SheetSection(
            title = stringResource(R.string.st_tr_response_format),
            summary = formatSummary,
            initiallyExpanded = true,
        ) {
            SettingsRadioRow(
                title = stringResource(R.string.st_tr_format_json_object),
                subtitle = stringResource(R.string.st_tr_format_json_object_desc),
                selected = format == OpenAiResponseFormat.JSON_OBJECT,
                onClick = { format = OpenAiResponseFormat.JSON_OBJECT },
            )
            SettingsRadioRow(
                title = stringResource(R.string.st_tr_format_json_schema),
                subtitle = stringResource(R.string.st_tr_format_json_schema_desc),
                selected = format == OpenAiResponseFormat.JSON_SCHEMA,
                onClick = { format = OpenAiResponseFormat.JSON_SCHEMA },
            )
            SettingsRadioRow(
                title = stringResource(R.string.st_tr_format_off),
                subtitle = stringResource(R.string.st_tr_format_off_desc),
                selected = format == OpenAiResponseFormat.OFF,
                onClick = { format = OpenAiResponseFormat.OFF },
            )
        }
        MiruTextField(
            value = headers,
            onValueChange = { headers = it.take(OPENAI_COMPAT_MAX_HEADERS_CHARS) },
            label = stringResource(R.string.st_tr_custom_headers),
            placeholder = "HTTP-Referer: https://example.com\nX-Title: MiruTime",
            supportingText = validationErrorText(headersErr)
                ?: stringResource(R.string.st_tr_custom_headers_tip),
            isError = headersErr != null,
            singleLine = false,
            minLines = 2,
            maxLines = 5,
            revealable = true,
            keyboardOptions = AsciiNoAutoCorrect,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = MiruSpace.S),
        )
        MiruTextField(
            value = extraBody,
            onValueChange = { extraBody = it.take(OPENAI_COMPAT_MAX_EXTRA_BODY_CHARS) },
            label = stringResource(R.string.st_tr_extra_body),
            placeholder = """{"safety_identifier": "user-id"}""",
            supportingText = validationErrorText(bodyErr)
                ?: stringResource(R.string.st_tr_extra_body_tip),
            isError = bodyErr != null,
            singleLine = false,
            minLines = 2,
            maxLines = 6,
            keyboardOptions = AsciiNoAutoCorrect,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = MiruSpace.M),
        )
        MiruTextField(
            value = responsePath,
            onValueChange = { responsePath = it.take(OPENAI_COMPAT_MAX_RESPONSE_PATH_CHARS) },
            label = stringResource(R.string.st_tr_response_path),
            placeholder = "choices[0].message.content",
            supportingText = validationErrorText(pathErr)
                ?: stringResource(R.string.st_tr_response_path_tip),
            isError = pathErr != null,
            singleLine = true,
            keyboardOptions = AsciiNoAutoCorrect,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = MiruSpace.M),
        )
    }
}
