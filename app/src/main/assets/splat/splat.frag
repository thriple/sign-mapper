#version 300 es
precision highp float;

in vec4 v_color;
in vec2 v_pos;
out vec4 fragColor;

void main() {
    float r2 = dot(v_pos, v_pos);
    if (r2 > 4.0) discard;
    float alpha = min(0.99, v_color.a * exp(-r2));
    if (alpha < 1.0 / 255.0) discard;
    // Premultiplied, blended back to front with (ONE, ONE_MINUS_SRC_ALPHA).
    fragColor = vec4(v_color.rgb * alpha, alpha);
}
