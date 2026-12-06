// Camera frame (YUV_420_888) -> neural-network input, in one pass: sample a region of the upright
// frame into an RGB float image (NHWC), with optional per-channel normalisation. Used for
//  - the pose model: the whole frame, letterboxed (yuvToRgbLetterbox), values 0..1
//  - the re-identification model: a person's box stretched to 128x256 (yuvCropToRgb), ImageNet-normalised.
// Called by com.cvfollow.android.vision.ImagePrepNative.

#include <jni.h>
#include <stdint.h>

static inline float clampf(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

typedef struct {
    const uint8_t *Y, *U, *V;
    int width, height, y_row_stride, uv_row_stride, uv_pixel_stride, rot;
} yuv_frame;

// Fills out[out_h][out_w][3]. Output pixel (ox, oy) samples upright-frame point
// (ox * ax + bx, oy * ay + by) (pixel centres). Points outside the frame get `fill`.
// Each channel is stored as (value/255 - mean[c]) / std[c].
static void sample_rgb(const yuv_frame *f, float *out, int out_w, int out_h,
                       float ax, float bx, float ay, float by,
                       const float mean[3], const float std[3], float fill) {
    const float inv_std[3] = {1.0f / std[0], 1.0f / std[1], 1.0f / std[2]};
    const float inv255 = 1.0f / 255.0f;
    const int w = f->width, h = f->height;
    for (int oy = 0; oy < out_h; oy++) {
        float *row = out + (size_t) oy * out_w * 3;
        const float uy = ((float) oy + 0.5f) * ay + by - 0.5f;
        for (int ox = 0; ox < out_w; ox++) {
            float *px = row + ox * 3;
            const float ux = ((float) ox + 0.5f) * ax + bx - 0.5f;

            // Upright -> sensor (source) coordinates.
            float sx, sy;
            switch (f->rot) {
                case 90:  sx = uy;                   sy = (float) (h - 1) - ux; break;
                case 180: sx = (float) (w - 1) - ux; sy = (float) (h - 1) - uy; break;
                case 270: sx = (float) (w - 1) - uy; sy = ux; break;
                default:  sx = ux;                   sy = uy; break;
            }
            if (sx < -0.5f || sy < -0.5f || sx > (float) w - 0.5f || sy > (float) h - 0.5f) {
                px[0] = px[1] = px[2] = fill;
                continue;
            }
            sx = clampf(sx, 0.0f, (float) (w - 1));
            sy = clampf(sy, 0.0f, (float) (h - 1));

            // Bilinear luma.
            const int x0 = (int) sx, y0 = (int) sy;
            const int x1 = x0 + 1 < w ? x0 + 1 : x0;
            const int y1 = y0 + 1 < h ? y0 + 1 : y0;
            const float fx = sx - (float) x0, fy = sy - (float) y0;
            const uint8_t *r0 = f->Y + (size_t) y0 * f->y_row_stride;
            const uint8_t *r1 = f->Y + (size_t) y1 * f->y_row_stride;
            const float yv = (r0[x0] * (1 - fx) + r0[x1] * fx) * (1 - fy) + (r1[x0] * (1 - fx) + r1[x1] * fx) * fy;

            // Nearest chroma (half resolution).
            const size_t ci = (size_t) (y0 >> 1) * f->uv_row_stride + (size_t) (x0 >> 1) * f->uv_pixel_stride;
            const float u = (float) f->U[ci] - 128.0f;
            const float v = (float) f->V[ci] - 128.0f;

            // BT.601 full range (camera YUV is JFIF).
            const float r = clampf(yv + 1.402f * v, 0.0f, 255.0f) * inv255;
            const float g = clampf(yv - 0.344136f * u - 0.714136f * v, 0.0f, 255.0f) * inv255;
            const float b = clampf(yv + 1.772f * u, 0.0f, 255.0f) * inv255;
            px[0] = (r - mean[0]) * inv_std[0];
            px[1] = (g - mean[1]) * inv_std[1];
            px[2] = (b - mean[2]) * inv_std[2];
        }
    }
}

static int get_frame(JNIEnv *env, yuv_frame *f, jobject y_buf, jobject u_buf, jobject v_buf,
                     jint width, jint height, jint y_row_stride, jint uv_row_stride,
                     jint uv_pixel_stride, jint rotation_degrees) {
    f->Y = (const uint8_t *) (*env)->GetDirectBufferAddress(env, y_buf);
    f->U = (const uint8_t *) (*env)->GetDirectBufferAddress(env, u_buf);
    f->V = (const uint8_t *) (*env)->GetDirectBufferAddress(env, v_buf);
    f->width = width;
    f->height = height;
    f->y_row_stride = y_row_stride;
    f->uv_row_stride = uv_row_stride;
    f->uv_pixel_stride = uv_pixel_stride;
    f->rot = ((rotation_degrees % 360) + 360) % 360;
    return f->Y && f->U && f->V;
}

// Whole upright frame, scaled by `scale` and offset by (pad_x, pad_y) into the output; values 0..1.
JNIEXPORT void JNICALL
Java_com_cvfollow_android_vision_ImagePrepNative_yuvToRgbLetterbox(
        JNIEnv *env, jclass clazz,
        jobject y_buf, jobject u_buf, jobject v_buf,
        jint width, jint height, jint y_row_stride, jint uv_row_stride, jint uv_pixel_stride,
        jint rotation_degrees,
        jobject out_buf, jint in_w, jint in_h,
        jfloat scale, jfloat pad_x, jfloat pad_y, jfloat fill) {
    yuv_frame f;
    float *out = (float *) (*env)->GetDirectBufferAddress(env, out_buf);
    if (!get_frame(env, &f, y_buf, u_buf, v_buf, width, height, y_row_stride, uv_row_stride,
                   uv_pixel_stride, rotation_degrees) || !out) return;
    const float zero[3] = {0, 0, 0}, one[3] = {1, 1, 1};
    const float inv = 1.0f / scale;
    sample_rgb(&f, out, in_w, in_h, inv, -pad_x * inv, inv, -pad_y * inv, zero, one, fill);
}

// Upright-frame rectangle (x1, y1)-(x2, y2) stretched to out_w x out_h, normalised with mean/std.
JNIEXPORT void JNICALL
Java_com_cvfollow_android_vision_ImagePrepNative_yuvCropToRgb(
        JNIEnv *env, jclass clazz,
        jobject y_buf, jobject u_buf, jobject v_buf,
        jint width, jint height, jint y_row_stride, jint uv_row_stride, jint uv_pixel_stride,
        jint rotation_degrees,
        jobject out_buf, jint out_w, jint out_h,
        jfloat x1, jfloat y1, jfloat x2, jfloat y2, jfloatArray mean_std) {
    yuv_frame f;
    float *out = (float *) (*env)->GetDirectBufferAddress(env, out_buf);
    if (!get_frame(env, &f, y_buf, u_buf, v_buf, width, height, y_row_stride, uv_row_stride,
                   uv_pixel_stride, rotation_degrees) || !out) return;
    float ms[6] = {0, 0, 0, 1, 1, 1};
    if (mean_std && (*env)->GetArrayLength(env, mean_std) >= 6) {
        (*env)->GetFloatArrayRegion(env, mean_std, 0, 6, ms);
    }
    // Outside the frame: the mean colour, i.e. 0 after normalisation.
    sample_rgb(&f, out, out_w, out_h, (x2 - x1) / (float) out_w, x1, (y2 - y1) / (float) out_h, y1,
               ms, ms + 3, 0.0f);
}
