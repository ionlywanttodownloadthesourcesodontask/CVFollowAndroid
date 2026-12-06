// Camera frame (YUV_420_888) -> neural-network input, in one pass:
// rotate to upright, scale and letterbox to the model's input size, convert to RGB float [0,1],
// written NHWC into a direct float buffer. Called by com.cvfollow.android.vision.ImagePrepNative.

#include <jni.h>
#include <math.h>
#include <stdint.h>

static inline float clampf(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

JNIEXPORT void JNICALL
Java_com_cvfollow_android_vision_ImagePrepNative_yuvToRgbLetterbox(
        JNIEnv *env, jclass clazz,
        jobject y_buf, jobject u_buf, jobject v_buf,
        jint width, jint height, jint y_row_stride, jint uv_row_stride, jint uv_pixel_stride,
        jint rotation_degrees,
        jobject out_buf, jint in_w, jint in_h,
        jfloat scale, jfloat pad_x, jfloat pad_y, jfloat fill) {
    const uint8_t *Y = (const uint8_t *) (*env)->GetDirectBufferAddress(env, y_buf);
    const uint8_t *U = (const uint8_t *) (*env)->GetDirectBufferAddress(env, u_buf);
    const uint8_t *V = (const uint8_t *) (*env)->GetDirectBufferAddress(env, v_buf);
    float *out = (float *) (*env)->GetDirectBufferAddress(env, out_buf);
    if (!Y || !U || !V || !out) return;

    const int rot = ((rotation_degrees % 360) + 360) % 360;
    const float inv_scale = 1.0f / scale;
    const float inv255 = 1.0f / 255.0f;

    for (int oy = 0; oy < in_h; oy++) {
        float *row = out + (size_t) oy * in_w * 3;
        // Upright-frame y for this output row (pixel centres).
        const float uy = ((float) oy + 0.5f - pad_y) * inv_scale - 0.5f;
        for (int ox = 0; ox < in_w; ox++) {
            float *px = row + ox * 3;
            const float ux = ((float) ox + 0.5f - pad_x) * inv_scale - 0.5f;

            // Upright -> sensor (source) coordinates.
            float sx, sy;
            switch (rot) {
                case 90:  sx = uy;                 sy = (float) (height - 1) - ux; break;
                case 180: sx = (float) (width - 1) - ux; sy = (float) (height - 1) - uy; break;
                case 270: sx = (float) (width - 1) - uy; sy = ux; break;
                default:  sx = ux;                 sy = uy; break;
            }
            if (sx < -0.5f || sy < -0.5f || sx > (float) width - 0.5f || sy > (float) height - 0.5f) {
                px[0] = px[1] = px[2] = fill; // letterbox padding
                continue;
            }
            sx = clampf(sx, 0.0f, (float) (width - 1));
            sy = clampf(sy, 0.0f, (float) (height - 1));

            // Bilinear luma.
            const int x0 = (int) sx, y0 = (int) sy;
            const int x1 = x0 + 1 < width ? x0 + 1 : x0;
            const int y1 = y0 + 1 < height ? y0 + 1 : y0;
            const float fx = sx - (float) x0, fy = sy - (float) y0;
            const uint8_t *r0 = Y + (size_t) y0 * y_row_stride;
            const uint8_t *r1 = Y + (size_t) y1 * y_row_stride;
            const float yv = (r0[x0] * (1 - fx) + r0[x1] * fx) * (1 - fy) + (r1[x0] * (1 - fx) + r1[x1] * fx) * fy;

            // Nearest chroma (half resolution).
            const size_t ci = (size_t) (y0 >> 1) * uv_row_stride + (size_t) (x0 >> 1) * uv_pixel_stride;
            const float u = (float) U[ci] - 128.0f;
            const float v = (float) V[ci] - 128.0f;

            // BT.601 full range (camera YUV is JFIF).
            px[0] = clampf(yv + 1.402f * v, 0.0f, 255.0f) * inv255;
            px[1] = clampf(yv - 0.344136f * u - 0.714136f * v, 0.0f, 255.0f) * inv255;
            px[2] = clampf(yv + 1.772f * u, 0.0f, 255.0f) * inv255;
        }
    }
}
