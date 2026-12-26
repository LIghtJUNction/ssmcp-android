package app.ssmcp.relay;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Full-screen Camera2 QR scanner for SSMCP device authorization links and codes.
 * Zero third-party libraries; decodes Y-plane luminance frames via {@link QrDecoder}.
 */
public final class QrScanActivity extends Activity {
    static final String EXTRA_RESULT = "app.ssmcp.relay.QR_RESULT";
    static final String EXTRA_ISSUER = "app.ssmcp.relay.QR_ISSUER";
    private static final int REQ_CAMERA = 401;

    private TextureView preview;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private HandlerThread bgThread;
    private Handler bgHandler;
    private final AtomicBoolean finished = new AtomicBoolean(false);
    private volatile long lastScanMs = 0;
    private String expectedIssuer;

    private static boolean zh() {
        return Locale.getDefault().getLanguage().startsWith("zh");
    }

    private static String lang(String c, String e) {
        return zh() ? c : e;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        expectedIssuer = getIntent().getStringExtra(EXTRA_ISSUER);
        if (expectedIssuer == null || expectedIssuer.isEmpty()) {
            expectedIssuer = "https://ssmcp.lmm.best/oauth/device";
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        preview = new TextureView(this);
        root.addView(preview, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        View overlay = new ViewfinderOverlay(this);
        root.addView(overlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        float d = getResources().getDisplayMetrics().density;
        TextView title = new TextView(this);
        title.setText(lang("扫码授权设备", "Scan QR to authorize"));
        title.setTextColor(Color.WHITE);
        title.setTextSize(19);
        title.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        tp.topMargin = (int) (48 * d);
        root.addView(title, tp);

        TextView hint = new TextView(this);
        hint.setText(lang("请对准终端或网页上的 SSMCP 授权二维码",
                "Point camera at the SSMCP authorization QR code"));
        hint.setTextColor(0xDDFFFFFF);
        hint.setTextSize(14);
        hint.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        hp.bottomMargin = (int) (108 * d);
        hp.leftMargin = (int) (24 * d);
        hp.rightMargin = (int) (24 * d);
        root.addView(hint, hp);

        TextView cancel = new TextView(this);
        cancel.setText(lang("取消", "Cancel"));
        cancel.setTextColor(Color.WHITE);
        cancel.setTextSize(15);
        cancel.setPadding((int) (28 * d), (int) (12 * d), (int) (28 * d), (int) (12 * d));
        cancel.setBackgroundColor(0x66000000);
        cancel.setOnClickListener(v -> {
            setResult(RESULT_CANCELED);
            finish();
        });
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        cp.bottomMargin = (int) (40 * d);
        root.addView(cancel, cp);

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        startBg();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            return;
        }
        startWhenReady();
    }

    @Override
    protected void onPause() {
        closeCamera();
        stopBg();
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] grants) {
        if (code == REQ_CAMERA) {
            if (grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) {
                startWhenReady();
            } else {
                Toast.makeText(this, lang("需要相机权限才能扫码授权",
                        "Camera permission is required to scan QR codes"), Toast.LENGTH_SHORT).show();
                setResult(RESULT_CANCELED);
                finish();
            }
        }
    }

    private void startBg() {
        bgThread = new HandlerThread("ssmcp-qr");
        bgThread.start();
        bgHandler = new Handler(bgThread.getLooper());
    }

    private void stopBg() {
        if (bgThread != null) {
            bgThread.quitSafely();
            try { bgThread.join(500); } catch (InterruptedException ignored) {}
            bgThread = null;
            bgHandler = null;
        }
    }

    private void startWhenReady() {
        if (preview.isAvailable()) {
            openCamera();
        } else {
            preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) { openCamera(); }
                @Override public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) {}
                @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { return true; }
                @Override public void onSurfaceTextureUpdated(SurfaceTexture s) {}
            });
        }
    }

    private void openCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        CameraManager mgr = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        if (mgr == null) { finish(); return; }
        try {
            String backId = null;
            for (String id : mgr.getCameraIdList()) {
                CameraCharacteristics ch = mgr.getCameraCharacteristics(id);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    backId = id;
                    break;
                }
            }
            if (backId == null) {
                String[] ids = mgr.getCameraIdList();
                if (ids.length == 0) { finish(); return; }
                backId = ids[0];
            }
            CameraCharacteristics ch = mgr.getCameraCharacteristics(backId);
            StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size scanSize = pickScanSize(map != null ? map.getOutputSizes(ImageFormat.YUV_420_888) : null);
            reader = ImageReader.newInstance(scanSize.getWidth(), scanSize.getHeight(), ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(this::onFrame, bgHandler);

            mgr.openCamera(backId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice dev) {
                    camera = dev;
                    startSession(scanSize);
                }
                @Override public void onDisconnected(CameraDevice dev) { dev.close(); camera = null; }
                @Override public void onError(CameraDevice dev, int err) { dev.close(); camera = null; finish(); }
            }, bgHandler);
        } catch (CameraAccessException | SecurityException e) {
            Toast.makeText(this, lang("无法打开相机", "Unable to open camera"), Toast.LENGTH_SHORT).show();
            finish();
        }
    }

    private static Size pickScanSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) return new Size(640, 480);
        Size best = sizes[0];
        int bestDiff = Integer.MAX_VALUE;
        for (Size s : sizes) {
            int pixels = s.getWidth() * s.getHeight();
            if (pixels < 320 * 240 || pixels > 1280 * 960) continue;
            int diff = Math.abs(s.getWidth() - 800) + Math.abs(s.getHeight() - 600);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best;
    }

    private void startSession(Size scanSize) {
        SurfaceTexture st = preview.getSurfaceTexture();
        if (st == null || camera == null || reader == null) return;
        st.setDefaultBufferSize(scanSize.getWidth(), scanSize.getHeight());
        Surface previewSurface = new Surface(st);
        Surface readerSurface = reader.getSurface();
        try {
            CaptureRequest.Builder req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            req.addTarget(previewSurface);
            req.addTarget(readerSurface);
            req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            camera.createCaptureSession(Arrays.asList(previewSurface, readerSurface), new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    if (camera == null) return;
                    session = s;
                    try { session.setRepeatingRequest(req.build(), null, bgHandler); }
                    catch (CameraAccessException ignored) {}
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) { finish(); }
            }, bgHandler);
        } catch (CameraAccessException ignored) {
            finish();
        }
    }

    private void onFrame(ImageReader r) {
        Image img = r.acquireLatestImage();
        if (img == null) return;
        try {
            if (finished.get()) return;
            long now = System.currentTimeMillis();
            if (now - lastScanMs < 150) return;
            lastScanMs = now;
            Image.Plane yPlane = img.getPlanes()[0];
            ByteBuffer buf = yPlane.getBuffer();
            byte[] bytes = new byte[buf.remaining()];
            buf.get(bytes);
            String decoded = QrDecoder.decode(bytes, img.getWidth(), img.getHeight(), yPlane.getRowStride());
            if (decoded != null) {
                try {
                    DeviceApproval.parse(decoded, expectedIssuer);
                    if (finished.compareAndSet(false, true)) {
                        runOnUiThread(() -> {
                            Intent out = new Intent();
                            out.putExtra(EXTRA_RESULT, decoded);
                            setResult(RESULT_OK, out);
                            finish();
                        });
                    }
                } catch (IllegalArgumentException ignored) {
                    // Non-SSMCP QR code; keep scanning
                }
            }
        } finally {
            img.close();
        }
    }

    private void closeCamera() {
        if (session != null) { session.close(); session = null; }
        if (camera != null) { camera.close(); camera = null; }
        if (reader != null) { reader.close(); reader = null; }
    }

    private static final class ViewfinderOverlay extends View {
        private final Paint shade = new Paint();
        private final Paint frame = new Paint(Paint.ANTI_ALIAS_FLAG);

        ViewfinderOverlay(Context ctx) {
            super(ctx);
            shade.setColor(0x88000000);
            frame.setColor(Color.WHITE);
            frame.setStyle(Paint.Style.STROKE);
            frame.setStrokeWidth(ctx.getResources().getDisplayMetrics().density * 3f);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            float size = Math.min(w, h) * 0.68f;
            float left = (w - size) / 2f;
            float top = (h - size) / 2f;
            float right = left + size;
            float bottom = top + size;
            canvas.drawRect(0, 0, w, top, shade);
            canvas.drawRect(0, bottom, w, h, shade);
            canvas.drawRect(0, top, left, bottom, shade);
            canvas.drawRect(right, top, w, bottom, shade);
            float corner = size * 0.12f;
            // Corner brackets
            canvas.drawLine(left, top, left + corner, top, frame);
            canvas.drawLine(left, top, left, top + corner, frame);
            canvas.drawLine(right - corner, top, right, top, frame);
            canvas.drawLine(right, top, right, top + corner, frame);
            canvas.drawLine(left, bottom - corner, left, bottom, frame);
            canvas.drawLine(left, bottom, left + corner, bottom, frame);
            canvas.drawLine(right, bottom - corner, right, bottom, frame);
            canvas.drawLine(right - corner, bottom, right, bottom, frame);
            RectF r = new RectF(left, top, right, bottom);
            Paint subtle = new Paint(frame);
            subtle.setAlpha(70);
            subtle.setStrokeWidth(1.5f);
            canvas.drawRect(r, subtle);
        }
    }
}
