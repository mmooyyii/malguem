package com.github.mmooyyii.malguem;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.view.View;

// 平板阅读界面里的图片页: 整页缩进屏幕居中, 双指可以放大, 放大后拖动平移.
// 只管怎么画; 手势在 ReaderActivity 里统一识别, 再调这里的 zoomBy / panBy
// (同一套手势还要管翻页和文字页, 分到两处识别会抢事件)
public class ZoomImageView extends View {

    private static final float MAX_ZOOM = 5f;

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Matrix matrix = new Matrix();
    private Bitmap bitmap;
    private float base = 1f; // 整页刚好放进视图的缩放比
    private float zoom = 1f; // 在 base 之上再放大多少倍, 1 = 整页
    private float tx, ty;    // 图片左上角在视图里的位置

    public ZoomImageView(Context context) {
        super(context);
    }

    // 换页; bmp 为 null 表示清空. 旧位图当场回收, 大图不等 GC. 新页一律回到整页大小
    public void setPage(Bitmap bmp) {
        var old = bitmap;
        bitmap = bmp;
        zoom = 1f;
        fit();
        invalidate();
        if (old != null && old != bmp) {
            old.recycle();
        }
    }

    public boolean isZoomed() {
        return zoom > 1.01f;
    }

    // 以 (fx, fy) 为中心缩放 factor 倍: 手指捏住的那一点缩放前后停在原地
    public void zoomBy(float factor, float fx, float fy) {
        if (bitmap == null) {
            return;
        }
        float next = Math.max(1f, Math.min(MAX_ZOOM, zoom * factor));
        float k = next / zoom;
        tx = fx - (fx - tx) * k;
        ty = fy - (fy - ty) * k;
        zoom = next;
        clamp();
        invalidate();
    }

    public void panBy(float dx, float dy) {
        if (bitmap == null) {
            return;
        }
        tx += dx;
        ty += dy;
        clamp();
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        fit(); // 转屏: 重新算整页缩放比, 放大倍数保留
    }

    private void fit() {
        int vw = getWidth(), vh = getHeight();
        if (bitmap == null || vw <= 0 || vh <= 0) {
            return;
        }
        base = Math.min((float) vw / bitmap.getWidth(), (float) vh / bitmap.getHeight());
        clamp();
    }

    // 比视图小的那个方向居中, 比视图大的方向不许拖出空白
    private void clamp() {
        float w = bitmap.getWidth() * base * zoom, h = bitmap.getHeight() * base * zoom;
        int vw = getWidth(), vh = getHeight();
        tx = w <= vw ? (vw - w) / 2f : Math.max(vw - w, Math.min(0, tx));
        ty = h <= vh ? (vh - h) / 2f : Math.max(vh - h, Math.min(0, ty));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (bitmap == null || bitmap.isRecycled()) {
            return;
        }
        float s = base * zoom;
        matrix.setScale(s, s);
        matrix.postTranslate(tx, ty);
        canvas.drawBitmap(bitmap, matrix, paint);
    }
}
