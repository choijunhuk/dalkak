package app.dalkak.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.dalkak.R
import app.dalkak.ui.icons.DalkakIcons
import app.dalkak.ui.theme.DalkakExtraColors
import app.dalkak.ui.theme.LocalDalkakColors

/** 매크로의 세 구역. 색은 막대와 아이콘에만 쓰고, 구분은 라벨 글자와 아이콘 모양도 함께 한다. */
enum class Role(@param:StringRes val label: Int, val icon: ImageVector) {
    When(R.string.role_when, DalkakIcons.Bolt),
    If(R.string.role_if, DalkakIcons.Funnel),
    Do(R.string.role_do, DalkakIcons.Arrow),
}

fun Role.color(colors: DalkakExtraColors): Color = when (this) {
    Role.When -> colors.roleWhen
    Role.If -> colors.roleIf
    Role.Do -> colors.roleDo
}

/** 왼쪽 4dp 색 막대 + 아이콘 + 라벨 + 문장. 매크로 카드용이다. 편집기의 구역(막대가 구역 전체에 걸림)은 별도 컴포넌트로 만든다. */
@Composable
fun RoleLine(role: Role, text: String, modifier: Modifier = Modifier) {
    val color = role.color(LocalDalkakColors.current)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .heightIn(min = 28.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier
                .padding(vertical = 2.dp)
                .width(4.dp)
                .fillMaxHeight()
                .background(color, RoundedCornerShape(2.dp)),
        )
        Icon(
            imageVector = role.icon,
            contentDescription = null,
            tint = color,
            modifier = Modifier.padding(start = 10.dp, top = 3.dp).size(18.dp),
        )
        Text(
            text = stringResource(role.label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 8.dp, top = 1.dp).widthIn(min = 30.dp),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(start = 8.dp).weight(1f),
        )
    }
}
