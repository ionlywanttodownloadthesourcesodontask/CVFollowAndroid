// JNI bridge between Kotlin (com.cvfollow.android.vision.AprilTagNative) and the AprilTag library.
//
// detect() takes the Y (greyscale) plane of a camera frame directly, without copying, runs
// detection, optionally removes lens distortion from the tag corners, estimates each tag's
// pose, and returns everything packed into a float array (layout documented below and in
// AprilTagNative.kt).

#include <jni.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>

#include "apriltag.h"
#include "apriltag_pose.h"
#include "tag16h5.h"
#include "tag25h9.h"
#include "tag36h11.h"
#include "tagStandard41h12.h"
#include "common/homography.h"
#include "common/zarray.h"

// Floats per detection in the result array. Keep in sync with AprilTagNative.kt.
#define FLOATS_PER_DETECTION 26

typedef struct {
    apriltag_detector_t *td;
    apriltag_family_t *tf;
    int family; // 0 tag36h11, 1 tag25h9, 2 tag16h5, 3 tagStandard41h12
} handle_t;

static apriltag_family_t *family_create(int family) {
    switch (family) {
        case 1: return tag25h9_create();
        case 2: return tag16h5_create();
        case 3: return tagStandard41h12_create();
        default: return tag36h11_create();
    }
}

static void family_destroy(int family, apriltag_family_t *tf) {
    switch (family) {
        case 1: tag25h9_destroy(tf); break;
        case 2: tag16h5_destroy(tf); break;
        case 3: tagStandard41h12_destroy(tf); break;
        default: tag36h11_destroy(tf); break;
    }
}

JNIEXPORT jlong JNICALL
Java_com_cvfollow_android_vision_AprilTagNative_create(
        JNIEnv *env, jclass clazz, jint family, jint threads, jfloat decimate, jfloat sigma,
        jboolean refine_edges) {
    handle_t *h = calloc(1, sizeof(handle_t));
    if (!h) return 0;
    h->family = family;
    h->tf = family_create(family);
    h->td = apriltag_detector_create();
    // Bits of error correction: more tolerates blur/damage, but small families then give false hits.
    const int bits = family == 2 ? 0 : (family == 1 ? 1 : 2);
    apriltag_detector_add_family_bits(h->td, h->tf, bits);
    h->td->nthreads = threads;
    h->td->quad_decimate = decimate;
    h->td->quad_sigma = sigma;
    h->td->refine_edges = refine_edges ? true : false;
    h->td->decode_sharpening = 0.25;
    return (jlong) (intptr_t) h;
}

JNIEXPORT void JNICALL
Java_com_cvfollow_android_vision_AprilTagNative_destroy(JNIEnv *env, jclass clazz, jlong handle) {
    handle_t *h = (handle_t *) (intptr_t) handle;
    if (!h) return;
    apriltag_detector_destroy(h->td);
    family_destroy(h->family, h->tf);
    free(h);
}

// Brown-Conrady model, OpenCV coefficient order k1, k2, p1, p2, k3. Maps a distorted pixel to
// where it would be with a perfect lens, by fixed-point iteration (as OpenCV's undistortPoints).
static void undistort_point(double *u, double *v, double fx, double fy, double cx, double cy,
                            const double *d) {
    const double k1 = d[0], k2 = d[1], p1 = d[2], p2 = d[3], k3 = d[4];
    const double xd = (*u - cx) / fx, yd = (*v - cy) / fy;
    double x = xd, y = yd;
    for (int i = 0; i < 10; i++) {
        const double r2 = x * x + y * y;
        const double radial = 1 + k1 * r2 + k2 * r2 * r2 + k3 * r2 * r2 * r2;
        const double dx = 2 * p1 * x * y + p2 * (r2 + 2 * x * x);
        const double dy = p1 * (r2 + 2 * y * y) + 2 * p2 * x * y;
        x = (xd - dx) / radial;
        y = (yd - dy) / radial;
    }
    *u = x * fx + cx;
    *v = y * fy + cy;
}

// Replaces the detection's corners, centre and homography with distortion-free versions so the
// pose estimate (which assumes a perfect lens) is correct.
static void undistort_detection(apriltag_detection_t *det, double fx, double fy, double cx,
                                double cy, const double *d) {
    zarray_t *corr = zarray_create(sizeof(float[4]));
    for (int i = 0; i < 4; i++) {
        undistort_point(&det->p[i][0], &det->p[i][1], fx, fy, cx, cy, d);
        // Tag-space corner coordinates, matching how apriltag.c orders det->p.
        float c[4] = {(i == 1 || i == 2) ? 1.0f : -1.0f, (i < 2) ? 1.0f : -1.0f,
                      (float) det->p[i][0], (float) det->p[i][1]};
        zarray_add(corr, c);
    }
    matd_t *H = homography_compute(corr, HOMOGRAPHY_COMPUTE_FLAG_SVD);
    zarray_destroy(corr);
    if (H) {
        matd_destroy(det->H);
        det->H = H;
        homography_project(det->H, 0, 0, &det->c[0], &det->c[1]);
    }
}

// Result layout, FLOATS_PER_DETECTION floats per tag:
//   0 id, 1 hamming (bits corrected), 2 decision margin,
//   3-10 corners x0 y0 x1 y1 x2 y2 x3 y3 (pixels, distortion removed if coefficients given),
//   11-12 centre x y,
//   13-21 rotation matrix R row-major (tag frame -> camera frame),
//   22-24 translation t in metres (camera frame: x right, y down, z forward, in sensor orientation),
//   25 pose error (object-space; smaller is better).
JNIEXPORT jfloatArray JNICALL
Java_com_cvfollow_android_vision_AprilTagNative_detect(
        JNIEnv *env, jclass clazz, jlong handle, jobject y_buffer, jint width, jint height,
        jint row_stride, jdouble tag_size, jdouble fx, jdouble fy, jdouble cx, jdouble cy,
        jdoubleArray distortion) {
    handle_t *h = (handle_t *) (intptr_t) handle;
    uint8_t *buf = (uint8_t *) (*env)->GetDirectBufferAddress(env, y_buffer);
    if (!h || !buf) return (*env)->NewFloatArray(env, 0);

    double dist[5] = {0, 0, 0, 0, 0};
    int has_dist = 0;
    if (distortion && (*env)->GetArrayLength(env, distortion) >= 5) {
        (*env)->GetDoubleArrayRegion(env, distortion, 0, 5, dist);
        for (int i = 0; i < 5; i++) if (dist[i] != 0) has_dist = 1;
    }

    image_u8_t im = {.width = width, .height = height, .stride = row_stride, .buf = buf};
    zarray_t *detections = apriltag_detector_detect(h->td, &im);
    const int n = zarray_size(detections);

    float *out = malloc(sizeof(float) * (n > 0 ? n : 1) * FLOATS_PER_DETECTION);
    for (int i = 0; i < n; i++) {
        apriltag_detection_t *det;
        zarray_get(detections, i, &det);
        if (has_dist) undistort_detection(det, fx, fy, cx, cy, dist);

        apriltag_detection_info_t info = {
                .det = det, .tagsize = tag_size, .fx = fx, .fy = fy, .cx = cx, .cy = cy};
        apriltag_pose_t pose = {0};
        const double err = estimate_tag_pose(&info, &pose);

        float *o = out + i * FLOATS_PER_DETECTION;
        o[0] = (float) det->id;
        o[1] = (float) det->hamming;
        o[2] = det->decision_margin;
        for (int k = 0; k < 4; k++) {
            o[3 + 2 * k] = (float) det->p[k][0];
            o[4 + 2 * k] = (float) det->p[k][1];
        }
        o[11] = (float) det->c[0];
        o[12] = (float) det->c[1];
        for (int k = 0; k < 9; k++) o[13 + k] = pose.R ? (float) pose.R->data[k] : NAN;
        for (int k = 0; k < 3; k++) o[22 + k] = pose.t ? (float) pose.t->data[k] : NAN;
        o[25] = (float) err;
        if (pose.R) matd_destroy(pose.R);
        if (pose.t) matd_destroy(pose.t);
    }
    apriltag_detections_destroy(detections);

    jfloatArray result = (*env)->NewFloatArray(env, n * FLOATS_PER_DETECTION);
    if (result && n > 0) (*env)->SetFloatArrayRegion(env, result, 0, n * FLOATS_PER_DETECTION, out);
    free(out);
    return result;
}
