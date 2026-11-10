package com.github.mmooyyii.malguem;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

// 漫画页的原生显示: 一页一张位图直接画, 不经 WebView.
// cbz 和 OPDS 页流的每一页本来就只是一张图, 给它包一层 html 再走一遍页面加载纯属浪费:
// 换页慢, 两栏完成时刻还对不齐 (所以才有翻页遮罩), 解码尺寸也控制不了.
// 滚动用的是 View 自带的 scrollY, 所以 scrollTo / canScrollVertically / OnScrollChangeListener
// 都和 WebView 一个用法, ComicActivity 的滚动与换栏逻辑两种视图通用
public class PageImageView extends View {

    public static final int FIT_WIDTH = 0; // 铺满栏宽, 高出一屏就上下滚
    public static final int FIT_PAGE = 1;  // 整页缩进一屏

    // 位图边长上限: 再大硬件加速画不出来 (超过 GPU 纹理尺寸, 表现是一片空白)
    private static final int MAX_EDGE = 4096;

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF dst = new RectF();
    private Bitmap bitmap;
    private int fit = FIT_WIDTH;
    private int contentHeight = 0;

    public PageImageView(Context context) {
        super(context);
        setFocusable(true);
    }

    // 换页; bmp 为 null 表示清空. 旧位图当场回收, 大图不等 GC
    public void setPage(Bitmap bmp, int fit) {
        var old = bitmap;
        bitmap = bmp;
        this.fit = fit;
        scrollTo(0, 0);
        layoutPage();
        invalidate();
        if (old != null && old != bmp) {
            old.recycle();
        }
    }

    public int maxScrollY() {
        return Math.max(0, contentHeight - getHeight());
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        layoutPage();
        if (getScrollY() > maxScrollY()) {
            scrollTo(0, maxScrollY());
        }
    }

    // 算出位图在内容坐标系里的落点: 适应宽度时铺满栏宽 (不足一屏高就垂直居中), 适应整页时等比缩进视图并居中
    private void layoutPage() {
        int vw = getWidth(), vh = getHeight();
        if (bitmap == null || vw <= 0 || vh <= 0) {
            contentHeight = 0;
            dst.setEmpty();
            return;
        }
        float bw = bitmap.getWidth(), bh = bitmap.getHeight();
        float scale = fit == FIT_PAGE ? Math.min(vw / bw, vh / bh) : vw / bw;
        float w = bw * scale, h = bh * scale;
        float left = (vw - w) / 2f;
        float top = h < vh ? (vh - h) / 2f : 0;
        dst.set(left, top, left + w, top + h);
        contentHeight = Math.max(vh, Math.round(h));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (bitmap != null && !bitmap.isRecycled()) {
            canvas.drawBitmap(bitmap, null, dst, paint);
        }
    }

    @Override
    protected int computeVerticalScrollRange() {
        return contentHeight;
    }

    // 按显示尺寸降采样解码 (后台线程调). 返回 null 表示这张图不适合原生显示, 调用方退回 WebView:
    // - 动图 gif (这里只会画出第一帧)
    // - 系统解不了的格式 (avif 要 Android 12, 而 WebView 只看内核版本)
    // - 适应宽度下解出来仍超过 MAX_EDGE 的超长图 (条漫), 要分块才画得出来
    public static Bitmap decode(byte[] bytes, int viewW, int viewH, int fit) {
        if (bytes == null || bytes.length < 4 || viewW <= 0 || viewH <= 0) {
            return null;
        }
        if (bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F') {
            return null;
        }
        var bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        int w = bounds.outWidth, h = bounds.outHeight;
        if (w <= 0 || h <= 0) {
            return null;
        }
        // 显示时的缩放比; 采样只能按 2 的幂缩, 取"解出来不小于显示尺寸"的最大一档, 画的时候再精确缩
        float scale = fit == FIT_PAGE ? Math.min((float) viewW / w, (float) viewH / h) : (float) viewW / w;
        int sample = 1;
        while (1f / (sample * 2) >= scale) {
            sample *= 2;
        }
        if (fit == FIT_PAGE) {
            while (Math.max(w, h) / sample > MAX_EDGE) {
                sample *= 2;
            }
        } else if (Math.max(w, h) / sample > MAX_EDGE) {
            return null;
        }
        var opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        try {
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        } catch (OutOfMemoryError e) {
            return null;
        }
    }
}
