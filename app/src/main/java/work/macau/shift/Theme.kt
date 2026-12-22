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

val THEMES = listOf(
    AppTheme("mint", "薄荷清新", false, Color(0xFFF2FAF6), Color.White, Color(0xFF1F2937),
        Color(0xFF6B7280), Color(0xFF0F766E), Color.White, Color(0xFFE2EFE9), Color(0xFFFDECEC),
        Color(0xFF0F766E), Color(0xFF155E75), Color(0xFFFFF7E6), Color(0xFF9A3412)),
    AppTheme("ocean", "海洋方塊", false, Color(0xFFF0F7FC), Color.White, Color(0xFF0C2D48),
        Color(0xFF5B7A90), Color(0xFF0284C7), Color.White, Color(0xFFDCEEF8), Color(0xFFFDECEC),
        Color(0xFF0369A1), Color(0xFF0E7490), Color(0xFFFFF7E6), Color(0xFF9A3412)),
    AppTheme("sakura", "櫻花", false, Color(0xFFFFF5F8), Color.White, Color(0xFF4A2436),
        Color(0xFF9C7284), Color(0xFFDB2777), Color.White, Color(0xFFFBE3EC), Color(0xFFFDECEC),
        Color(0xFFBE185D), Color(0xFF9D174D), Color(0xFFFFF7E6), Color(0xFF9A3412)),
    AppTheme("minimal", "極簡黑白", false, Color(0xFFF7F7F7), Color.White, Color(0xFF111827),
        Color(0xFF6B7280), Color(0xFF111827), Color.White, Color(0xFFE5E7EB), Color(0xFFFDECEC),
        Color(0xFF1F2937), Color(0xFF374151), Color(0xFFFFF7E6), Color(0xFF9A3412)),
    AppTheme("neon", "深夜霓虹", true, Color(0xFF0B1020), Color(0xFF151B33), Color(0xFFE5E9FF),
        Color(0xFF8B93B8), Color(0xFF22D3EE), Color(0xFF06202A), Color(0xFF26305A), Color(0xFF3A1626),
        Color(0xFF0E7490), Color(0xFF155E75), Color(0xFF3A2A10), Color(0xFFFDBA74)),
    AppTheme("star", "星空", true, Color(0xFF171233), Color(0xFF221A4D), Color(0xFFEDE9FF),
        Color(0xFFA79FD6), Color(0xFFA78BFA), Color(0xFF1E1040), Color(0xFF372C6E), Color(0xFF3A1626),
        Color(0xFF4C1D95), Color(0xFF312E81), Color(0xFF3A2A10), Color(0xFFFDBA74)),
    AppTheme("gold", "暗金奢華", true, Color(0xFF171310), Color(0xFF241D16), Color(0xFFF5EBDD),
        Color(0xFFB8A88F), Color(0xFFD97706), Color(0xFF2A1A05), Color(0xFF3D3222), Color(0xFF3A1D16),
        Color(0xFF92400E), Color(0xFF78350F), Color(0xFF3A2A10), Color(0xFFFDBA74)),
    AppTheme("forest", "森林", false, Color(0xFFF4F8EE), Color.White, Color(0xFF24351A),
        Color(0xFF6B7F5C), Color(0xFF4D7C0F), Color.White, Color(0xFFE3EFD3), Color(0xFFFDECEC),
        Color(0xFF3F6212), Color(0xFF365314), Color(0xFFFFF7E6), Color(0xFF9A3412))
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
