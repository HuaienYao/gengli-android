package work.macau.shift

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

data class AppTheme(
    val id: String, val name: String, val dark: Boolean,
    val bg: Color, val surface: Color, val text: Color, val muted: Color,
    val accent: Color, val onAccent: Color, val border: Color, val leaveBg: Color,
    val cardA: Color, val cardB: Color, val warnBg: Color, val warnText: Color
)

val WORK_GREEN = Color(0xFF10B981)
val LEAVE_RED = Color(0xFFE5484D)
val OT_ORANGE = Color(0xFFF97316)

// 18 套與網站 themes.css 一致（順序/配色）；上班綠 WORK_GREEN、放假紅 LEAVE_RED 不隨主題變
val THEMES = listOf(
    AppTheme("mint", "薄荷清新", false, Color(0xFFF2FAF6), Color(0xFFFFFFFF), Color(0xFF1F2937),
        Color(0xFF6B7280), Color(0xFF0F766E), Color(0xFFFFFFFF), Color(0xFFE2EFE9), Color(0xFFFDECEC),
        Color(0xFF0F766E), Color(0xFF155E75), Color(0xFFFFF7ED), Color(0xFF9A3412)),
    AppTheme("ocean", "海洋方塊", false, Color(0xFFEEF4FB), Color(0xFFFFFFFF), Color(0xFF0C2D48),
        Color(0xFF5B7A90), Color(0xFF0284C7), Color(0xFFFFFFFF), Color(0xFFCBD5E1), Color(0xFFFDF0F0),
        Color(0xFF0369A1), Color(0xFF0284C7), Color(0xFFFFF7ED), Color(0xFF9A3412)),
    AppTheme("sakura", "櫻花", false, Color(0xFFFFF5F7), Color(0xFFFFFFFF), Color(0xFF4A2436),
        Color(0xFF9C7284), Color(0xFFDB2777), Color(0xFFFFFFFF), Color(0xFFFBE3EC), Color(0xFFFFE4E6),
        Color(0xFFDB2777), Color(0xFFF472B6), Color(0xFFFFF7ED), Color(0xFF9A3412)),
    AppTheme("neon", "深夜霓虹", true, Color(0xFF0B1020), Color(0xFF111827), Color(0xFFE2E8F0),
        Color(0xFF94A3B8), Color(0xFF22D3EE), Color(0xFF06202A), Color(0xFF263449), Color(0xFF2A1215),
        Color(0xFF111827), Color(0xFF0E7490), Color(0xFF3A2A10), Color(0xFFFDBA74)),
    AppTheme("minimal", "極簡黑白", false, Color(0xFFFFFFFF), Color(0xFFFFFFFF), Color(0xFF111111),
        Color(0xFF6B7280), Color(0xFF111827), Color(0xFFFFFFFF), Color(0xFFE5E5E5), Color(0xFFFAFAFA),
        Color(0xFF111111), Color(0xFF374151), Color(0xFFFFF7ED), Color(0xFF9A3412)),
    AppTheme("warm", "暖陽卡片", false, Color(0xFFFFF7ED), Color(0xFFFFFFFF), Color(0xFF431407),
        Color(0xFF9A6B4F), Color(0xFFEA580C), Color(0xFFFFFFFF), Color(0xFFFED7AA), Color(0xFFFDF0F0),
        Color(0xFFEA580C), Color(0xFFF59E0B), Color(0xFFFFF7ED), Color(0xFF9A3412)),
    AppTheme("glass", "玻璃擬態", false, Color(0xFFD8E6F7), Color(0x8CFFFFFF), Color(0xFF164E63),
        Color(0xFF38617A), Color(0xFF0E7490), Color(0xFFFFFFFF), Color(0xFFBFE3F2), Color(0xFFFEE2E2),
        Color(0xFF155E75), Color(0xFF7C6BB5), Color(0xFFFFF7ED), Color(0xFF9A3412)),
    AppTheme("paper", "復古紙質", false, Color(0xFFF7F0DD), Color(0xFFFFFDF4), Color(0xFF44403C),
        Color(0xFF78716C), Color(0xFF57534E), Color(0xFFFFFFFF), Color(0xFFC9BFA5), Color(0xFFF5E6E0),
        Color(0xFF57534E), Color(0xFF78716C), Color(0xFFFFF7ED), Color(0xFF9A3412)),
    AppTheme("pixel", "像素遊戲", true, Color(0xFF1A1C2C), Color(0xFF252A45), Color(0xFFF4F4F4),
        Color(0xFF94B0C2), Color(0xFF38B764), Color(0xFF0B2013), Color(0xFF3D4468), Color(0xFF3A2430),
        Color(0xFF29366F), Color(0xFF1A1C2C), Color(0xFF3A2A10), Color(0xFFFDBA74)),
    AppTheme("star", "星空", true, Color(0xFF171233), Color(0xFF221A4D), Color(0xFFE0E7FF),
        Color(0xFFA5B4FC), Color(0xFFA78BFA), Color(0xFF1E1040), Color(0xFF372C6E), Color(0xFF3A1626),
        Color(0xFF312E81), Color(0xFF4C1D95), Color(0xFF3A2A10), Color(0xFFFDBA74)),
    AppTheme("forest", "森林", false, Color(0xFFF0F7EE), Color(0xFFE3F0DD), Color(0xFF24351A),
        Color(0xFF4D6B4D), Color(0xFF166534), Color(0xFFFFFFFF), Color(0xFFC6DEC0), Color(0xFFFDECEC),
        Color(0xFF166534), Color(0xFF365314), Color(0xFFFFF7ED), Color(0xFF9A3412)),
    AppTheme("candy", "糖果", false, Color(0xFFFFF5F7), Color(0xFFFFFFFF), Color(0xFF500F2E),
        Color(0xFFB0567F), Color(0xFFDB2777), Color(0xFFFFFFFF), Color(0xFFFBCFE8), Color(0xFFFDF0F0),
        Color(0xFFF472B6), Color(0xFFA78BFA), Color(0xFFFFF7ED), Color(0xFF9A3412)),
    AppTheme("ink", "水墨中國風", false, Color(0xFFFAF8F2), Color(0xFFFFFDF8), Color(0xFF292524),
        Color(0xFF78716C), Color(0xFF292524), Color(0xFFFFFFFF), Color(0xFFE7E0CF), Color(0xFFF5ECEC),
        Color(0xFF292524), Color(0xFF44403C), Color(0xFFFFF7ED), Color(0xFF9A3412)),
    AppTheme("memphis", "孟菲斯幾何", false, Color(0xFFFFFBEB), Color(0xFFFFFFFF), Color(0xFF111827),
        Color(0xFF6B7280), Color(0xFF111827), Color(0xFFFFFFFF), Color(0xFF111111), Color(0xFFFDF0F0),
        Color(0xFF111827), Color(0xFF374151), Color(0xFFFFF7ED), Color(0xFF9A3412)),
    AppTheme("cream", "奶油ins", false, Color(0xFFFDF6EC), Color(0xFFFFFDF8), Color(0xFF4A3421),
        Color(0xFFA98A68), Color(0xFFB07D4F), Color(0xFFFFFFFF), Color(0xFFEAD9C2), Color(0xFFFDF0EC),
        Color(0xFFD6A05A), Color(0xFFB07D4F), Color(0xFFFFF7ED), Color(0xFF9A3412)),
    AppTheme("gold", "暗金奢華", true, Color(0xFF141210), Color(0xFF1C1917), Color(0xFFECE5D8),
        Color(0xFFC9B48A), Color(0xFFD97706), Color(0xFF2A1A05), Color(0xFF453B2C), Color(0xFF2A1A1A),
        Color(0xFF292524), Color(0xFF44403C), Color(0xFF3A2A10), Color(0xFFFDBA74)),
    AppTheme("lemon", "清新檸檬", false, Color(0xFFFEFCE8), Color(0xFFFEF9C3), Color(0xFF422006),
        Color(0xFF854D0E), Color(0xFF65A30D), Color(0xFFFFFFFF), Color(0xFFFDE68A), Color(0xFFFEE2E2),
        Color(0xFF65A30D), Color(0xFFCA8A04), Color(0xFFFFF7ED), Color(0xFF9A3412)),
    AppTheme("nordic", "北歐簡約", false, Color(0xFFF4F6F8), Color(0xFFFFFFFF), Color(0xFF2E3B47),
        Color(0xFF7D8FA3), Color(0xFF5B7A99), Color(0xFFFFFFFF), Color(0xFFDDE3E8), Color(0xFFFDF3F3),
        Color(0xFF5B7A99), Color(0xFF7D8FA3), Color(0xFFFFF7ED), Color(0xFF9A3412))
)

fun themeById(id: String) = THEMES.firstOrNull { it.id == id } ?: THEMES[0]
val LocalTheme = staticCompositionLocalOf { THEMES[0] }

@Composable
fun GengLiTheme(theme: AppTheme, content: @Composable () -> Unit) {
    val scheme = if (theme.dark) darkColorScheme(
        primary = theme.accent, onPrimary = theme.onAccent, background = theme.bg,
        surface = theme.surface, onBackground = theme.text, onSurface = theme.text,
        onSurfaceVariant = theme.muted, outline = theme.border
    ) else lightColorScheme(
        primary = theme.accent, onPrimary = theme.onAccent, background = theme.bg,
        surface = theme.surface, onBackground = theme.text, onSurface = theme.text,
        onSurfaceVariant = theme.muted, outline = theme.border
    )
    androidx.compose.runtime.CompositionLocalProvider(LocalTheme provides theme) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
