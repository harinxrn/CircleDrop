package com.dropit.sender.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Minimal monochrome stroke icons (24dp viewport) so we avoid bundling
 * the multi-megabyte material-icons-extended artifact.
 */
object CircleDropIcons {
    private fun icon(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply(block).build()

    val BrandMark: ImageVector by lazy {
        icon("CircleDropMark") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
            ) {
                moveTo(12f, 2.75f)
                arcTo(9.25f, 9.25f, 0f, true, true, 11.99f, 2.75f)
            }
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
            ) {
                moveTo(12f, 7.25f)
                lineTo(12f, 15.75f)
            }
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(8.25f, 12.5f)
                lineTo(12f, 16.25f)
                lineTo(15.75f, 12.5f)
            }
        }
    }

    val Laptop: ImageVector by lazy {
        icon("Laptop") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.7f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(5f, 6f)
                lineTo(19f, 6f)
                arcTo(1f, 1f, 0f, false, true, 20f, 7f)
                lineTo(20f, 15f)
                lineTo(4f, 15f)
                lineTo(4f, 7f)
                arcTo(1f, 1f, 0f, false, true, 5f, 6f)
                close()
                moveTo(2f, 18f)
                lineTo(22f, 18f)
            }
        }
    }

    val Tv: ImageVector by lazy {
        icon("Tv") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.7f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(4f, 5f)
                lineTo(20f, 5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 21.5f, 6.5f)
                lineTo(21.5f, 15.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 20f, 17f)
                lineTo(4f, 17f)
                arcTo(1.5f, 1.5f, 0f, false, true, 2.5f, 15.5f)
                lineTo(2.5f, 6.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 4f, 5f)
                close()
                moveTo(8f, 20f)
                lineTo(16f, 20f)
                moveTo(12f, 17f)
                lineTo(12f, 20f)
            }
        }
    }

    val Phone: ImageVector by lazy {
        icon("Phone") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.7f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(8f, 3f)
                lineTo(16f, 3f)
                arcTo(1.5f, 1.5f, 0f, false, true, 17.5f, 4.5f)
                lineTo(17.5f, 19.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 16f, 21f)
                lineTo(8f, 21f)
                arcTo(1.5f, 1.5f, 0f, false, true, 6.5f, 19.5f)
                lineTo(6.5f, 4.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 8f, 3f)
                close()
                moveTo(10.5f, 18f)
                lineTo(13.5f, 18f)
            }
        }
    }

    val File: ImageVector by lazy {
        icon("File") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.7f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(14f, 3f)
                lineTo(7f, 3f)
                arcTo(1.5f, 1.5f, 0f, false, false, 5.5f, 4.5f)
                lineTo(5.5f, 19.5f)
                arcTo(1.5f, 1.5f, 0f, false, false, 7f, 21f)
                lineTo(17f, 21f)
                arcTo(1.5f, 1.5f, 0f, false, false, 18.5f, 19.5f)
                lineTo(18.5f, 7.5f)
                lineTo(14f, 3f)
                close()
                moveTo(14f, 3f)
                lineTo(14f, 7.5f)
                lineTo(18.5f, 7.5f)
            }
        }
    }

    val ChevronRight: ImageVector by lazy {
        icon("ChevronRight") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(9.5f, 6.5f)
                lineTo(15f, 12f)
                lineTo(9.5f, 17.5f)
            }
        }
    }

    val ChevronDown: ImageVector by lazy {
        icon("ChevronDown") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(6.5f, 9.5f)
                lineTo(12f, 15f)
                lineTo(17.5f, 9.5f)
            }
        }
    }

    val ArrowBack: ImageVector by lazy {
        icon("ArrowBack") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(19f, 12f)
                lineTo(5f, 12f)
                moveTo(11f, 6f)
                lineTo(5f, 12f)
                lineTo(11f, 18f)
            }
        }
    }

    val Check: ImageVector by lazy {
        icon("Check") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2.0f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(5.5f, 12.5f)
                lineTo(10f, 17f)
                lineTo(18.5f, 7.5f)
            }
        }
    }

    val CheckCircle: ImageVector by lazy {
        icon("CheckCircle") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
            ) {
                moveTo(12f, 3f)
                arcTo(9f, 9f, 0f, true, true, 11.99f, 3f)
            }
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(8f, 12.3f)
                lineTo(10.8f, 15f)
                lineTo(16f, 9.2f)
            }
        }
    }

    val Clock: ImageVector by lazy {
        icon("Clock") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.7f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 3.5f)
                arcTo(8.5f, 8.5f, 0f, true, true, 11.99f, 3.5f)
                moveTo(12f, 7.5f)
                lineTo(12f, 12f)
                lineTo(15f, 14f)
            }
        }
    }

    val Warning: ImageVector by lazy {
        icon("Warning") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.7f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 4f)
                lineTo(21f, 19.5f)
                lineTo(3f, 19.5f)
                close()
                moveTo(12f, 10f)
                lineTo(12f, 14f)
                moveTo(12f, 16.8f)
                lineTo(12f, 17f)
            }
        }
    }

    val Home: ImageVector by lazy {
        icon("Home") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(4f, 10.5f)
                lineTo(12f, 4f)
                lineTo(20f, 10.5f)
                moveTo(6f, 9.2f)
                lineTo(6f, 19.5f)
                lineTo(18f, 19.5f)
                lineTo(18f, 9.2f)
            }
        }
    }

    val Settings: ImageVector by lazy {
        icon("Settings") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.7f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 9f)
                arcTo(3f, 3f, 0f, true, true, 11.99f, 9f)
                moveTo(19.4f, 15f)
                lineTo(21f, 13.5f)
                lineTo(21f, 10.5f)
                lineTo(19.4f, 9f)
                lineTo(19.8f, 6.8f)
                lineTo(17.2f, 4.2f)
                lineTo(15f, 4.6f)
                lineTo(13.5f, 3f)
                lineTo(10.5f, 3f)
                lineTo(9f, 4.6f)
                lineTo(6.8f, 4.2f)
                lineTo(4.2f, 6.8f)
                lineTo(4.6f, 9f)
                lineTo(3f, 10.5f)
                lineTo(3f, 13.5f)
                lineTo(4.6f, 15f)
                lineTo(4.2f, 17.2f)
                lineTo(6.8f, 19.8f)
                lineTo(9f, 19.4f)
                lineTo(10.5f, 21f)
                lineTo(13.5f, 21f)
                lineTo(15f, 19.4f)
                lineTo(17.2f, 19.8f)
                lineTo(19.8f, 17.2f)
                close()
            }
        }
    }

    val Plus: ImageVector by lazy {
        icon("Plus") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
            ) {
                moveTo(12f, 5.5f)
                lineTo(12f, 18.5f)
                moveTo(5.5f, 12f)
                lineTo(18.5f, 12f)
            }
        }
    }

    val Search: ImageVector by lazy {
        icon("Search") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
            ) {
                moveTo(10.8f, 4f)
                arcTo(6.8f, 6.8f, 0f, true, true, 10.79f, 4f)
                moveTo(15.8f, 15.8f)
                lineTo(20f, 20f)
            }
        }
    }

    val Download: ImageVector by lazy {
        icon("Download") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 4.5f)
                lineTo(12f, 15f)
                moveTo(7.5f, 10.8f)
                lineTo(12f, 15.3f)
                lineTo(16.5f, 10.8f)
                moveTo(5f, 19.5f)
                lineTo(19f, 19.5f)
            }
        }
    }

    fun forDeviceAlias(alias: String): ImageVector {
        val lower = alias.lowercase()
        return when {
            "tv" in lower || "tcl" in lower || "bravia" in lower || "shield" in lower -> Tv
            "phone" in lower || "pixel" in lower || "android" in lower || "galaxy" in lower || "mobile" in lower || "oneplus" in lower -> Phone
            else -> Laptop
        }
    }
}
