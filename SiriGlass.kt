package com.apple.siri.clean

import android.graphics.RuntimeShader
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ShaderBrush

/*
 * Стекло Siri, подогнанное по кадрам референс-видео: тёмный верх, «мениск», дисперсия
 * (тёплое с одной стороны волны, холодное с другой), блик по нижней кромке и сияние в карточке ответа.
 * Один пиксельный шейдер (Android 13+).
 */
private const val SRC = """
uniform float2 size;
uniform float t;
uniform float level;
uniform float px;
uniform float kind;     // 0 — капля прослушивания, 1 — капсула ответа
uniform float corner;
uniform float unit;     // ширина экрана в пикселях
uniform float show;     // проявление волны / сияния

float ss(float a, float b, float x) { return smoothstep(a, b, x); }
float sq(float x) { return x * x; }

float3 pal(float i) {
    if (i < 0.5) return float3(0.36, 0.62, 1.00);
    if (i < 1.5) return float3(1.00, 0.64, 0.34);
    if (i < 2.5) return float3(1.00, 0.42, 0.36);
    if (i < 3.5) return float3(0.52, 0.58, 1.00);
    if (i < 4.5) return float3(0.34, 0.60, 1.00);
    return float3(0.62, 0.90, 0.82);
}

// изогнутая осевая линия волны: провисает в центре и бежит
float waveLine(float x) {
    float dome = clamp(1.0 - x * x, 0.0, 1.0);
    return 0.555 + 0.052 * pow(dome, 1.5) + (0.007 + 0.014 * level) * sin(x * 3.0 - t * 2.2) * dome;
}

// граница нижнего стекла: идёт под волной и плавно загибается по краям
float meniscus(float x) {
    float low = 0.030 * pow(clamp(1.0 - sq(x / 0.9), 0.0, 1.0), 1.4);
    float curl = sq(clamp((abs(x) - 0.74) / 0.24, 0.0, 1.0));
    return waveLine(x) + low + 0.11 * curl;
}

float band(float v, float top, float bot, float sig) {
    return ss(-sig, sig, v - top) * ss(-sig, sig, bot - v);
}

half4 main(float2 p) {
    float u = p.x / size.x;
    float v = p.y / size.y;
    float nx = 2.0 * u - 1.0;
    float2 c2 = size * 0.5;
    float e;                                   // расстояние до края внутрь, px
    if (kind < 0.5) {
        float2 q = abs(p - c2) / c2;
        float d = pow(pow(q.x, 2.4) + pow(q.y, 2.4), 1.0 / 2.4);
        e = (1.0 - d) * c2.y;
    } else {
        float r = min(corner, c2.y);
        float2 q = abs(p - c2) - c2 + float2(r);
        e = -(length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r);
    }
    float inside = clamp(e + 0.5, 0.0, 1.0);
    float3 col = float3(0.0);
    float al;

    if (kind < 0.5) {
        al = 1.0 - 0.20 * ss(0.40, 0.66, v) - 0.34 * ss(0.64, 1.0, v);
        float haze = 0.40 * pow(ss(0.50, 1.02, v), 1.25) * exp(-sq(nx / 0.74)) + 0.07 * ss(0.56, 0.66, v);
        col += haze * float3(0.82, 0.86, 0.90);

        float ym = meniscus(nx);
        float slope = (meniscus(nx + 0.01) - meniscus(nx - 0.01)) / 0.02 * (2.0 * size.y / size.x);
        float dist = abs(p.y - ym * size.y) / sqrt(1.0 + slope * slope);
        float men = exp(-sq(dist / (1.5 * px))) * 0.21 * (1.0 - ss(0.93, 0.99, abs(nx)));
        col += men * float3(0.80, 0.88, 1.00);

        float env = pow(clamp(1.0 - sq(nx / 0.90), 0.0, 1.0), 1.8);
        float c = waveLine(nx);
        float top = c - env * (0.038 + level * 0.15) * (1.0 + 0.22 * sin(nx * 3.1 + t * 3.3));
        float bot = c + env * (0.022 + level * 0.11) * (1.0 + 0.22 * sin(nx * 2.3 - t * 2.7 + 1.0));
        float disp = 0.022 * cos(t * 1.1);
        float sig = 0.042;
        float3 vv = float3(
            v + disp * (1.0 + 0.6 * level * sin(nx * 4.0 + t * 2.0)),
            v,
            v - disp * (1.0 + 0.6 * level * sin(nx * 4.0 + t * 2.0 + 2.0)));
        float3 b = float3(band(vv.r, top, bot, sig), band(vv.g, top, bot, sig), band(vv.b, top, bot, sig));
        float3 wave = b * pow(env, 0.45) * (0.80 + level * 0.8) + exp(-abs(vv - float3(c)) / 0.075) * env * 0.30;
        float core = exp(-sq((v - c) / (0.016 + 0.05 * level * env))) * pow(env, 0.8);
        float lum = (wave.r + wave.g + wave.b) / 3.0;
        wave = wave * (0.78 + 0.14 * level) + float3(lum * (0.22 - 0.14 * level));
        float side = clamp(nx * 1.4, -1.0, 1.0);
        float3 tint = float3(1.0) + side * float3(-0.22, 0.0, 0.22) * (1.0 - core);
        float green = exp(-sq((nx + 0.25) / 0.35)) * ss(0.0, 0.09, c - v) * level;
        col += (wave * tint * (float3(1.0) - green * float3(0.45, 0.0, 0.85)) + float3(core * (0.45 + 0.4 * level))) * show;

        float rim = exp(-sq((e - 1.3 * px) / (1.1 * px))) * (0.07 + 0.74 * ss(0.45, 0.98, v)) * ss(0.12, 0.40, v);
        col += rim * float3(0.86, 0.92, 1.00);
        col += float3(exp(-max(e, 0.0) / (9.0 * px)) * 0.13 * ss(0.5, 1.0, v));
    } else {
        al = 1.0 - 0.10 * ss(0.6, 1.0, v);
        float ph = mod(t / 0.9, 6.0);
        float i = floor(ph);
        float f = ss(0.0, 1.0, ph - i);
        float3 a = mix(pal(i), pal(mod(i + 1.0, 6.0)), f);
        float3 bb = mix(pal(mod(i + 3.0, 6.0)), pal(mod(i + 4.0, 6.0)), f);
        float env = clamp(1.0 - sq(nx / 0.90), 0.0, 1.0);
        float gl = unit * 0.125;
        float dy = size.y - p.y;
        float arch = unit * 0.040 * env * (0.8 + 0.2 * sin(nx * 2.0 + t * 1.7));
        float up = exp(-pow(max(dy - arch * 0.5, 0.0) / (gl * 0.62), 1.4)) * pow(env, 0.7) * 0.74;
        col += up * a * show;
        col += exp(-sq((dy - arch * 0.55) / (unit * 0.010))) * pow(env, 1.2) * 0.50 * (0.70 * a + float3(0.30)) * show;
        col += exp(-sq((dy - unit * 0.008) / (unit * 0.006))) * env * 0.70 * bb * show;
        float rim = exp(-sq((e - 1.2 * px) / (1.0 * px))) * (0.16 + 0.74 * ss(0.6, 1.0, v)) * ss(0.15, 0.50, v);
        col += rim * float3(0.90, 0.93, 1.00);
    }
    return half4(half3(clamp(col, 0.0, 1.0) * inside), half(al * inside));
}
"""

/** Если шейдер не соберётся на телефоне, будет простой рисунок вместо вылета (ошибка видна в Logcat, тег SiriGlass). */
val hasSiriShader: Boolean by lazy {
    Build.VERSION.SDK_INT >= 33 && try {
        RuntimeShader(SRC); true
    } catch (e: Exception) {
        Log.e("SiriGlass", "shader", e); false
    }
}

/** Значения читаются внутри Canvas, поэтому каждый кадр перерисовывается только стекло. */
@RequiresApi(33)
@Composable
fun SiriGlass(
    modifier: Modifier,
    answer: Boolean,
    unitPx: Float,
    time: () -> Float,
    level: () -> Float,
    show: () -> Float,
) {
    val shader = remember { RuntimeShader(SRC) }
    val brush = remember(shader) { ShaderBrush(shader) }
    Canvas(modifier) {
        if (size.width < 1f || size.height < 1f) return@Canvas
        shader.setFloatUniform("size", size.width, size.height)
        shader.setFloatUniform("t", time())
        shader.setFloatUniform("level", level())
        shader.setFloatUniform("px", unitPx / if (answer) 540f else 575f * 0.4f)
        shader.setFloatUniform("kind", if (answer) 1f else 0f)
        shader.setFloatUniform("corner", unitPx * 0.126f)
        shader.setFloatUniform("unit", unitPx)
        shader.setFloatUniform("show", show())
        drawRect(brush)
    }
}
