package com.tailscale.ipn

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal enum class PromptSymbol {
  Stop,
  Update,
  Success,
  Error,
}

@Composable
internal fun LinkPrompt(
    symbol: PromptSymbol,
    title: String,
    body: String,
    action: String,
    onAction: () -> Unit,
    onDismiss: () -> Unit,
    secondary: String? = null,
    notes: String = "",
    progress: Float? = null,
) {
  val colors = MaterialTheme.colorScheme
  val destructive = symbol == PromptSymbol.Stop
  val accent =
      when (symbol) {
        PromptSymbol.Stop,
        PromptSymbol.Error -> colors.error
        PromptSymbol.Success -> Color(0xFF16AA79)
        PromptSymbol.Update -> colors.primary
      }
  Dialog(
      onDismissRequest = onDismiss,
      properties = DialogProperties(usePlatformDefaultWidth = false),
  ) {
    val entrance = remember { Animatable(0f) }
    LaunchedEffect(Unit) { entrance.animateTo(1f, tween(190)) }
    Surface(
        modifier =
            Modifier.widthIn(max = 392.dp)
                .fillMaxWidth(.89f)
                .graphicsLayer {
                  alpha = entrance.value
                  scaleX = .95f + .05f * entrance.value
                  scaleY = scaleX
                }
                .semantics { paneTitle = title },
        shape = RoundedCornerShape(28.dp),
        color = colors.surface,
    ) {
      Column(
          modifier = Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Spacer(Modifier.height(6.dp))
        PromptMark(symbol, accent)
        Spacer(Modifier.height(16.dp))
        Text(
            title,
            Modifier.semantics { heading() },
            textAlign = TextAlign.Center,
            fontWeight = FontWeight.Bold,
            fontSize = 21.sp,
            lineHeight = 27.sp,
            letterSpacing = (-.4).sp,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            body,
            color = colors.onSurfaceVariant,
            fontSize = 15.sp,
            lineHeight = 22.sp,
            textAlign = TextAlign.Center,
        )
        if (notes.isNotBlank() && progress == null) {
          Spacer(Modifier.height(16.dp))
          Text(
              notes,
              Modifier.fillMaxWidth()
                  .heightIn(max = 160.dp)
                  .background(colors.background, RoundedCornerShape(14.dp))
                  .verticalScroll(rememberScrollState())
                  .padding(14.dp),
              fontSize = 14.sp,
              lineHeight = 21.sp,
          )
        }
        Spacer(Modifier.height(22.dp))
        val button = Modifier.fillMaxWidth().heightIn(min = 50.dp)
        val shape = RoundedCornerShape(15.dp)
        if (progress == null) {
          Button(
              onClick = onAction,
              modifier = button,
              shape = shape,
              colors =
                  ButtonDefaults.buttonColors(
                      containerColor = if (destructive) colors.error else colors.primary,
                      contentColor = if (destructive) colors.onError else colors.onPrimary,
                  ),
          ) {
            Text(
                action,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
                textAlign = TextAlign.Center,
            )
          }
        } else {
          LinearProgressIndicator(
              progress = { progress },
              modifier = Modifier.fillMaxWidth().height(7.dp),
              color = colors.primary,
              trackColor = colors.surfaceVariant,
          )
          Spacer(Modifier.height(6.dp))
          Text("${(progress * 100).toInt()}%", color = colors.onSurfaceVariant, fontSize = 14.sp)
        }
        if (secondary != null) {
          Spacer(Modifier.height(10.dp))
          Button(
              onClick = onDismiss,
              modifier = button,
              shape = shape,
              colors =
                  ButtonDefaults.buttonColors(
                      containerColor = colors.surfaceVariant,
                      contentColor = colors.onSurface,
                  ),
          ) {
            Text(
                secondary,
                fontWeight = FontWeight.Medium,
                fontSize = 16.sp,
                textAlign = TextAlign.Center,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun PromptMark(symbol: PromptSymbol, tint: Color) {
  Canvas(Modifier.size(58.dp).background(tint.copy(alpha = .12f), CircleShape)) {
    val unit = size.width / 58f
    fun line(x1: Int, y1: Int, x2: Int, y2: Int) {
      drawLine(
          tint,
          Offset(x1 * unit, y1 * unit),
          Offset(x2 * unit, y2 * unit),
          3 * unit,
          StrokeCap.Round,
      )
    }
    when (symbol) {
      PromptSymbol.Stop ->
          drawRoundRect(
              tint,
              Offset(19 * unit, 19 * unit),
              Size(20 * unit, 20 * unit),
              CornerRadius(5 * unit),
          )
      PromptSymbol.Update -> {
        line(29, 17, 29, 33)
        line(21, 26, 29, 34)
        line(37, 26, 29, 34)
        line(18, 40, 40, 40)
      }
      PromptSymbol.Success -> {
        line(18, 29, 26, 37)
        line(26, 37, 41, 21)
      }
      PromptSymbol.Error -> {
        line(29, 18, 29, 31)
        drawCircle(tint, 2 * unit, Offset(29 * unit, 39 * unit))
      }
    }
  }
}
