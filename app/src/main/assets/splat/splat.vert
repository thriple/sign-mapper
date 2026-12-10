#version 300 es
// Gaussian splats as screen-space ellipses (EWA projection). Shared by the app (GLES 3.0) and the
// desktop shader test (WebGL2). Splat data layout: see SplatCloud.kt (7 RGBA32F texels per splat,
// 512 splats per texture row).
precision highp float;
precision highp int;
precision highp sampler2D;

uniform sampler2D u_data;
uniform mat4 u_view;      // world to camera; camera looks down -z, y up
uniform vec2 u_focal;     // focal length in pixels (x, y)
uniform vec2 u_viewport;  // pixels
uniform vec3 u_eye;       // camera position (world), for view-dependent colour

in vec2 a_corner;         // quad corner, -2..2
in uint a_index;          // splat index, per instance, in back-to-front order

out vec4 v_color;
out vec2 v_pos;

vec4 texel(uint i, uint k) {
    uint t = i * 7u + k;
    return texelFetch(u_data, ivec2(int(t % 3584u), int(t / 3584u)), 0);
}

void main() {
    vec3 center = texel(a_index, 0u).xyz;
    vec4 cam = u_view * vec4(center, 1.0);
    float d = -cam.z;
    // Behind the camera, or far outside the view: drop.
    vec2 lim = 1.3 * u_viewport / (2.0 * u_focal);
    if (d < 0.05 || abs(cam.x / d) > lim.x || abs(cam.y / d) > lim.y) {
        gl_Position = vec4(0.0, 0.0, 2.0, 1.0);
        return;
    }
    vec4 c1 = texel(a_index, 1u);
    vec4 c2 = texel(a_index, 2u);
    mat3 sigma = mat3(c1.x, c1.y, c1.z, c1.y, c1.w, c2.x, c1.z, c2.x, c2.y);
    mat3 w = mat3(u_view);
    mat3 m = w * sigma * transpose(w);
    // Rows of the projection's Jacobian (screen x, y with y up) at this point.
    vec3 j0 = vec3(u_focal.x / d, 0.0, u_focal.x * cam.x / (d * d));
    vec3 j1 = vec3(0.0, u_focal.y / d, u_focal.y * cam.y / (d * d));
    float a = dot(j0, m * j0) + 0.3;
    float b = dot(j0, m * j1);
    float c = dot(j1, m * j1) + 0.3;
    float mid = 0.5 * (a + c);
    float rad = length(vec2(0.5 * (a - c), b));
    float l1 = mid + rad;
    float l2 = max(mid - rad, 0.1);
    vec2 v1 = abs(b) > 1e-9 ? normalize(vec2(b, l1 - a)) : (a >= c ? vec2(1.0, 0.0) : vec2(0.0, 1.0));
    vec2 major = min(sqrt(2.0 * l1), 1024.0) * v1;
    vec2 minor = min(sqrt(2.0 * l2), 1024.0) * vec2(v1.y, -v1.x);

    vec4 col = texel(a_index, 3u);
    vec3 dir = normalize(center - u_eye);
    vec3 rgb = col.rgb + 0.48860251 * (-dir.y * texel(a_index, 4u).rgb + dir.z * texel(a_index, 5u).rgb - dir.x * texel(a_index, 6u).rgb);
    v_color = vec4(max(rgb, 0.0), col.a);
    v_pos = a_corner;

    vec2 ndc = vec2(u_focal.x * cam.x / d, u_focal.y * cam.y / d) * 2.0 / u_viewport;
    vec2 off = (a_corner.x * major + a_corner.y * minor) * 2.0 / u_viewport;
    gl_Position = vec4(ndc + off, 0.0, 1.0);
}
