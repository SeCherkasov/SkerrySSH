package app.skerry.ui.design

import androidx.compose.ui.text.TextRange

// Touch input methods do not stream a composition the desktop funnel needs to suppress: the
// soft keyboard's composing edits belong to the same per-edit emit the funnel has always done.
// Reporting none keeps the mobile byte stream exactly as it shipped.
internal actual fun Any.compositionRangeOrNull(): TextRange? = null
