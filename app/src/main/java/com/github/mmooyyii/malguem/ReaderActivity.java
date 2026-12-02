package com.github.mmooyyii.malguem;

import android.annotation.SuppressLint;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.OverScroller;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;

// 平板版的阅读界面. 电视上分漫画 (左右双栏) 和小说两个界面, 是因为横屏一屏放得下两页;
// 平板竖着拿, 一屏就是一页, 用不着分: 这里一页一页地看, 每页自己决定怎么显示 ——
// - 纯图片的页 (cbz / OPDS 页流 / epub 里只包一张图的页) 解成位图原生显示, 双指缩放
// - 文字页走 WebView, 用 NovelStyle 的多列分页排成一屏一屏的
// - 原生显示不了的图 (动图, 条漫那样的长图) 也走 WebView, 铺满屏宽上下滚
// 翻页: 点屏幕左右两侧 / 左右滑 / 音量键; 点中间出菜单
public class ReaderActivity extends AppCompatActivity {

    private static final int SHOW_IMAGE = 0;  // 原生图片
    private static final int SHOW_PAGER = 1;  // WebView, 章内分页
    private static final int SHOW_SCROLL = 2; // WebView, 上下滚 (长图, 或分页没排成的文字页)

    // 高宽比超过这个数的图当长图 (条漫): 整页缩进一屏会小得看不清
    private static final float STRIP_RATIO = 3f;
    // 位图按视图的几倍解码: 留出双指放大的余量, 不然一放大就糊
    private static final int DECODE_SCALE = 2;

    // 预取任务: 把 [from, to) 拉进缓存, 并把 from 那页提前解码成位图
    private static final class Prefetch {
        final int from, to, vw, vh;

        Prefetch(int from, int to, int vw, int vh) {
            this.from = from;
            this.to = to;
            this.vw = vw;
            this.vh = vh;
        }
    }

    // 提前解码好的页. 位图是按解码时的视图尺寸降采样的, 转屏后尺寸对不上就不用
    private static final class Decoded {
        final Bitmap bitmap;
        final int vw, vh;

        Decoded(Bitmap bitmap, int vw, int vh) {
            this.bitmap = bitmap;
            this.vw = vw;
            this.vh = vh;
        }
    }

    // 后台加载一页的结果: 有 bmp 就原生显示, 否则拿 html 交给 WebView.
    // image 表示这页本来是一张图 (只是原生显示不了), WebView 里按图片而不是按文字排
    private static final class Loaded {
        Bitmap bmp;
        String html;
        boolean image;
    }

    private final BlockingQueue<Prefetch> taskQueue = new LinkedBlockingQueue<>();
    private final ConcurrentHashMap<Integer, Decoded> predecoded = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newFixedThreadPool(1);
    // 当前页的加载放到这个线程, 避免在 UI 线程上做 IO 造成 ANR
    private final ExecutorService loadExecutor = Executors.newSingleThreadExecutor();

    private ViewGroup root;
    private ZoomImageView imageView;
    private WebView web; // 第一次遇到要它显示的页才建; 整本都是图片的书全程不建
    private SmoothScroller webScroller;
    private OverScroller flinger;
    private TextView pageView;
    private android.widget.ProgressBar pageLoading;
    private AlertDialog progressDialog;

    private int showing = SHOW_IMAGE;
    private int pagerPages = 0;
    private int pagerPage = 0;
    // 每次换页递增: 连续快翻时用它丢弃上一页的迟到结果
    private volatile int generation = 0;

    Book book;
    int page; // 当前 spine 项 (图片书就是页码, 文字书是章)
    int resource_id;
    String book_uri;
    ResourceInterface client;
    boolean rtl;        // 从右到左 (日漫): 点左侧/往右滑是下一页; 按书存在 epub 表
    int theme;          // 阅读主题, 下标对应 NovelStyle.THEME_*, 全局设置
    boolean showPage;   // 底部页码, 全局设置
    boolean volumeKeys; // 音量键翻页, 全局设置

    private SharedPreferences prefs;
    private GestureDetector gestures;
    private ScaleGestureDetector scaleGestures;
    // 这一次按下到抬起之间捏过: 抬手那一下不再算点击或滑动翻页
    private boolean scaled;

    @SuppressLint("ClickableViewAccessibility")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_reader);
        Fullscreen.apply(this);
        root = findViewById(R.id.readerRoot);
        pageView = findViewById(R.id.pageNumberTextView);
        pageLoading = findViewById(R.id.pageLoading);
        imageView = new ZoomImageView(this);
        root.addView(imageView, 0, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        flinger = new OverScroller(this);

        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        theme = NovelStyle.validTheme(prefs.getInt("novel_theme", 0));
        showPage = prefs.getBoolean("pad_show_page", false);
        volumeKeys = prefs.getBoolean("pad_volume_keys", true);
        pageView.setVisibility(showPage ? View.VISIBLE : View.GONE);
        applyBackground();

        // 所有触摸都由最上面这层接住, 下面的图片视图和 WebView 一概收不到:
        // 翻页/缩放/滚动只在这一处判, 不会和 WebView 自己的滚动、长按选字、点链接抢
        var listener = new Gestures();
        gestures = new GestureDetector(this, listener);
        scaleGestures = new ScaleGestureDetector(this, listener);
        findViewById(R.id.touchLayer).setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                scaled = false;
            }
            scaleGestures.onTouchEvent(e);
            gestures.onTouchEvent(e);
            return true;
        });

        var intent = getIntent();
        resource_id = intent.getIntExtra("resource_id", 1);
        book_uri = intent.getStringExtra("book_uri");
        client = ResourceInterface.from_json(intent.getStringExtra("client"));
        progressDialog = new AlertDialog.Builder(this)
                .setView(LayoutInflater.from(this).inflate(R.layout.progress_bar, null))
                .setCancelable(false)
                .create();
        openBook();

        executor.submit(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    var n = taskQueue.take();
                    try {
                        // 先把紧接着的那一页拉下来解码好 (往后翻直接换位图), 再去拉剩下的预取窗口
                        book.prepare(n.from, n.from + 1);
                        var bmp = decode(book.pageImage(n.from), n.vw, n.vh);
                        if (bmp != null) {
                            var old = predecoded.put(n.from, new Decoded(bmp, n.vw, n.vh));
                            if (old != null) {
                                old.bitmap.recycle();
                            }
                        }
                        book.prepare(n.from, n.to);
                    } catch (Exception | OutOfMemoryError ignore) {
                        // 预取失败不算错, 翻到那页时还会正常加载
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void openBook() {
        progressDialog.show();
        loadExecutor.execute(() -> {
            try {
                var db = Database.getInstance(this).getDatabase();
                var info = db.get_epub_info(resource_id, book_uri);
                page = info.current_page;
                rtl = info.rtl;
                // 有持久化索引时 0 次往返完成开书; OPDS 漫画走服务端页流 (见 Books.open)
                book = Books.open(client.to_json(), book_uri, client, db);
                runOnUiThread(() -> {
                    if (isDestroyed()) {
                        return; // 活动已销毁时窗口已被系统回收, 再 dismiss 会抛 View not attached
                    }
                    progressDialog.dismiss();
                    notifyPageChanged(info.page_offset);
                    showHintOnce();
                });
            } catch (Exception e) {
                // 打开失败必须关掉不可取消的进度框并退出, 否则界面永久卡在转圈上
                runOnUiThread(() -> {
                    if (isDestroyed()) {
                        return;
                    }
                    progressDialog.dismiss();
                    Toast.makeText(this, getString(R.string.open_book_failed, Errors.describe(this, e)),
                            Toast.LENGTH_LONG).show();
                    finish();
                });
            }
        });
    }

    // 点哪里翻页屏幕上看不出来, 第一次开书时说一声
    private void showHintOnce() {
        if (prefs.getBoolean("pad_hint_shown", false)) {
            return;
        }
        prefs.edit().putBoolean("pad_hint_shown", true).apply();
        Toast.makeText(this, R.string.reader_hint, Toast.LENGTH_LONG).show();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            Fullscreen.apply(this); // 阅读菜单关掉后系统栏可能被放回来, 重新藏一次
        }
    }

    // 转屏不重建界面 (清单里的 configChanges). 图片视图自己会按新尺寸重新摆;
    // WebView 里的分页是按旧宽度排的, 得重排一遍再按比例回到原位置
    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        root.post(() -> {
            if (book != null && showing != SHOW_IMAGE && !isDestroyed()) {
                notifyPageChanged(currentRatio());
            }
        });
    }

    @Override
    protected void onPause() {
        // 在 onPause 保存进度, 覆盖 HOME 键/进程回收等非返回键的退出路径; 开书失败时 book 为 null 则跳过
        if (book != null) {
            var db = Database.getInstance(this).getDatabase();
            db.save_history(resource_id, book_uri, book.total_pages(), page, currentRatio());
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        loadExecutor.shutdownNow();
        stopScrolling();
        imageView.setPage(null);
        for (var d : predecoded.values()) {
            d.bitmap.recycle();
        }
        predecoded.clear();
        if (web != null) {
            // 规范销毁 WebView 以释放其 native 内存
            root.removeView(web);
            web.stopLoading();
            web.loadUrl("about:blank");
            web.removeAllViews();
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    // ---- 加载与显示 ----

    private int viewW() {
        return root.getWidth() > 0 ? root.getWidth() : getResources().getDisplayMetrics().widthPixels;
    }

    private int viewH() {
        return root.getHeight() > 0 ? root.getHeight() : getResources().getDisplayMetrics().heightPixels;
    }

    // 后台线程: 把图片字节解成位图; 返回 null 表示这张图不适合原生显示 (不是图 / 长图 / 动图 / 系统解不了)
    private static Bitmap decode(byte[] bytes, int vw, int vh) {
        if (bytes == null) {
            return null;
        }
        var bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || (float) bounds.outHeight / bounds.outWidth > STRIP_RATIO) {
            return null;
        }
        return PageImageView.decode(bytes, vw * DECODE_SCALE, vh * DECODE_SCALE, PageImageView.FIT_PAGE);
    }

    // 后台线程: 取出这一页该怎么显示
    private Loaded load(int p, int total, int vw, int vh) {
        var out = new Loaded();
        if (p >= total) {
            return out;
        }
        // 预取线程已经解好了就直接拿; 尺寸对不上 (中途转过屏) 的作废
        var ready = predecoded.remove(p);
        if (ready != null) {
            if (ready.vw == vw && ready.vh == vh) {
                out.bmp = ready.bitmap;
                out.image = true;
                return out;
            }
            ready.bitmap.recycle();
        }
        byte[] bytes = null;
        try {
            bytes = book.pageImage(p);
        } catch (Exception ignore) {
            // 取不到就当它不是图片页, 下面按 html 显示 (那边会给出加载失败的提示页)
        }
        if (bytes != null) {
            out.image = true;
            out.bmp = decode(bytes, vw, vh);
        }
        if (out.bmp == null) {
            out.html = book.page(p);
        }
        return out;
    }

    // offset 是页内位置万分比: 文字页恢复到章内读到的地方, 往回翻时传 10000 落在上一章末尾
    private void notifyPageChanged(int offset) {
        final int total = book.total_pages();
        final int p = Math.max(0, Math.min(page, total - 1));
        page = p;
        stopScrolling();
        pageLoading.setVisibility(View.VISIBLE);
        // 丢弃还在排队的过时预取, 把带宽让给当前页
        taskQueue.clear();
        final int gen = ++generation;
        final int vw = viewW(), vh = viewH();
        loadExecutor.execute(() -> {
            if (gen != generation) {
                return; // 连续快翻: 中间路过的页不用加载, 直接去加载最后停下的那页
            }
            try {
                book.prepare(p, p + 1);
            } catch (Exception ignore) {
            }
            final var got = load(p, total, vw, vh);
            // 剩下没用上的提前解码结果 (往回翻/跳页了) 清掉, 别攒着占内存
            for (var key : predecoded.keySet()) {
                var stale = predecoded.remove(key);
                if (stale != null) {
                    stale.bitmap.recycle();
                }
            }
            runOnUiThread(() -> {
                if (isDestroyed() || gen != generation) {
                    if (got.bmp != null) {
                        got.bmp.recycle();
                    }
                    return;
                }
                pageLoading.setVisibility(View.GONE);
                if (got.html != null) {
                    showWeb(got.html, got.image, offset, gen);
                } else {
                    showImage(got.bmp); // bmp 也没有 (空书) 就是清空
                }
                updateProgressLabel();
                // 图片一页一张大图, 预取窗口挖深些抗快翻; 文字按章取, 5 章足够
                int from = Math.min(p + 1, total);
                int to = Math.min(p + 1 + (got.image ? 16 : 5), total);
                if (from < to) {
                    taskQueue.offer(new Prefetch(from, to, vw, vh));
                }
            });
        });
    }

    private void showImage(Bitmap bmp) {
        showing = SHOW_IMAGE;
        pagerPages = 0;
        pagerPage = 0;
        imageView.setPage(bmp);
        imageView.setVisibility(View.VISIBLE);
        if (web != null) {
            web.setVisibility(View.INVISIBLE);
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private WebView web() {
        if (web == null) {
            web = new WebView(this);
            var s = web.getSettings();
            s.setAllowFileAccess(true);
            s.setAllowContentAccess(true);
            s.setUseWideViewPort(false);
            s.setJavaScriptEnabled(true);
            s.setTextZoom(prefs.getInt("novel_text_zoom", 100));
            web.setOverScrollMode(View.OVER_SCROLL_NEVER);
            web.setBackgroundColor(NovelStyle.THEME_BG[theme]);
            root.addView(web, 0, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            webScroller = new SmoothScroller(web);
        }
        return web;
    }

    // image=true 是原生显示不了的图 (长图/动图): 铺满屏宽上下滚; 否则是文字页, 排成章内分页
    private void showWeb(String html, boolean image, int offset, int gen) {
        var w = web();
        showing = image ? SHOW_SCROLL : SHOW_PAGER;
        pagerPages = 0;
        pagerPage = 0;
        imageView.setVisibility(View.GONE);
        imageView.setPage(null);
        w.setVisibility(View.VISIBLE);
        // 先藏起来: 新页会先按普通竖排画出来, 再被 JS 改成多列并跳到目标位置, 直接显示会看到排版闪一下
        w.setAlpha(0f);
        w.scrollTo(0, 0);
        w.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                var req = Books.webPath(request.getUrl().getPath());
                if (req == null) {
                    return super.shouldInterceptRequest(view, request);
                }
                try {
                    var file = book.GetResource(req);
                    var type = book.GetMediaType(req);
                    return new WebResourceResponse(type, "UTF-8", new ByteArrayInputStream(file));
                } catch (Exception e) {
                    return super.shouldInterceptRequest(view, request);
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (gen != generation) {
                    return;
                }
                // 内容布局完成后再分页并恢复位置; 在 loadData 之前动位置会被加载重置, 恢复无效
                if (image) {
                    reveal(offset, gen);
                } else {
                    setupPager(offset, gen);
                }
            }
        });
        w.loadDataWithBaseURL("file:///android_asset/",
                image ? decorateImage(html) : NovelStyle.decorate(html, theme), "text/html", "UTF-8", null);
    }

    // 长图/动图页的样式: 去掉边距, 图片铺满屏宽, 高度随它去 (上下滚着看)
    private String decorateImage(String html) {
        var css = "<style>html,body{margin:0;background:"
                + String.format("#%06x", NovelStyle.THEME_BG[theme] & 0xFFFFFF) + " !important}"
                + "img,image{display:block;width:100% !important;height:auto !important;"
                + "max-width:none !important;max-height:none !important}"
                + "svg{width:100% !important;height:auto !important}</style>";
        int i = html.toLowerCase().indexOf("</head>");
        if (i >= 0) {
            return html.substring(0, i) + css + html.substring(i);
        }
        return css + html;
    }

    // 内容排完后建立章内分页, 再按万分比跳到上次读到的位置
    private void setupPager(int offset, int gen) {
        web.evaluateJavascript(NovelStyle.pagerInit(), value -> {
            if (gen != generation || web == null) {
                return;
            }
            pagerPages = NovelStyle.parseJsInt(value);
            if (pagerPages > 0) {
                int target = pagerPages <= 1 ? 0
                        : (int) Math.round((double) offset * (pagerPages - 1) / 10000.0);
                gotoPagerPage(target, false);
            } else {
                showing = SHOW_SCROLL; // 分页没生效 (老 WebView): 退回上下滚
            }
            reveal(offset, gen);
        });
    }

    // 等排好版的那一帧确实上屏了再露出来; 上下滚的页这时内容高度才是准的, 顺便按万分比滚到位
    private void reveal(int offset, int gen) {
        web.postVisualStateCallback(gen, new WebView.VisualStateCallback() {
            @Override
            public void onComplete(long requestId) {
                if (gen != generation || web == null) {
                    return;
                }
                if (showing == SHOW_SCROLL && offset > 0) {
                    web.scrollTo(0, (int) ((long) offset * webMaxScroll() / 10000));
                }
                web.setAlpha(1f);
                updateProgressLabel();
            }
        });
    }

    private void gotoPagerPage(int n, boolean animate) {
        pagerPage = Math.max(0, Math.min(Math.max(0, pagerPages - 1), n));
        web.evaluateJavascript(NovelStyle.pagerGo(pagerPage, animate), null);
        updateProgressLabel();
    }

    @SuppressWarnings("deprecation")
    private int webMaxScroll() {
        return Math.max(0, (int) (web.getContentHeight() * web.getScale()) - web.getHeight());
    }

    // 页内位置的万分比 (0-10000): 分页时按页序, 上下滚时按滚动位置, 图片页恒为 0.
    // 存的是"这一页里读到百分之几", 所以改字号、转屏重排后都还指着同一个地方
    private int currentRatio() {
        if (showing == SHOW_PAGER) {
            return pagerPages <= 1 ? 0 : (int) (10000L * pagerPage / (pagerPages - 1));
        }
        if (showing == SHOW_SCROLL && web != null) {
            int max = Math.max(1, webMaxScroll());
            return (int) (10000L * Math.max(0, Math.min(max, web.getScrollY())) / max);
        }
        return 0;
    }

    // 文字页给"本章第几页 + 全书百分比" (重排式排版没有稳定的全书总页数), 其余给页码
    private String progressText() {
        int total = book.total_pages();
        if (showing == SHOW_PAGER && pagerPages > 0) {
            var pct = String.format(java.util.Locale.US, "%.1f", book.progress(page, currentRatio()) / 100.0);
            return getString(R.string.novel_pager, pagerPage + 1, pagerPages, pct);
        }
        return getString(R.string.page, Math.min(page + 1, total), total);
    }

    private void updateProgressLabel() {
        if (book != null) {
            pageView.setText(progressText());
        }
    }

    // 外层和 WebView 同色: 换页时 WebView 暂时透明, 露出来的底色不能不一样
    private void applyBackground() {
        int bg = NovelStyle.THEME_BG[theme];
        root.setBackgroundColor(bg);
        if (web != null) {
            web.setBackgroundColor(bg);
        }
    }

    // ---- 翻页 ----

    // dir: 1 = 往后, -1 = 往前. 页内还有内容 (章内下一页 / 长图没滚到头) 就先走页内的, 到头才换页
    private void turn(int dir) {
        if (book == null) {
            return;
        }
        if (showing == SHOW_PAGER && pagerPages > 0) {
            int next = pagerPage + dir;
            if (next >= 0 && next < pagerPages) {
                gotoPagerPage(next, true);
                return;
            }
        }
        if (showing == SHOW_SCROLL && web != null && web.canScrollVertically(dir)) {
            flinger.forceFinished(true);
            webScroller.pageScroll(dir);
            return;
        }
        int total = book.total_pages();
        if (dir > 0) {
            if (page >= total - 1) {
                Toast.makeText(this, R.string.last_page, Toast.LENGTH_SHORT).show();
                return;
            }
            page++;
            notifyPageChanged(0);
        } else {
            if (page <= 0) {
                Toast.makeText(this, R.string.first_page, Toast.LENGTH_SHORT).show();
                return;
            }
            page--;
            notifyPageChanged(10000); // 往回翻落在上一章最后一页, 才像连续往回读
        }
    }

    private void stopScrolling() {
        flinger.forceFinished(true);
        if (webScroller != null) {
            webScroller.cancel();
        }
    }

    private final Runnable flingStep = new Runnable() {
        @Override
        public void run() {
            if (web != null && flinger.computeScrollOffset()) {
                web.scrollTo(0, flinger.getCurrY());
                web.postOnAnimation(this);
            }
        }
    };

    private final class Gestures extends GestureDetector.SimpleOnGestureListener
            implements ScaleGestureDetector.OnScaleGestureListener {

        @Override
        public boolean onDown(@NonNull MotionEvent e) {
            stopScrolling();
            return true;
        }

        // 点一下: 左右两侧各三成宽翻页, 中间出菜单 (rtl 时左侧是下一页).
        // 不做双击: 那得等一会儿确认不是双击才能响应单击, 翻页会发粘
        @Override
        public boolean onSingleTapUp(@NonNull MotionEvent e) {
            if (scaled || book == null) {
                return true;
            }
            float w = root.getWidth();
            if (e.getX() < w * 0.3f) {
                turn(rtl ? 1 : -1);
            } else if (e.getX() > w * 0.7f) {
                turn(rtl ? -1 : 1);
            } else {
                showReaderMenu();
            }
            return true;
        }

        @Override
        public boolean onScroll(MotionEvent e1, @NonNull MotionEvent e2, float dx, float dy) {
            if (showing == SHOW_IMAGE) {
                if (imageView.isZoomed()) {
                    imageView.panBy(-dx, -dy);
                }
            } else if (showing == SHOW_SCROLL && web != null) {
                web.scrollTo(0, Math.max(0, Math.min(webMaxScroll(), web.getScrollY() + (int) dy)));
            }
            return true;
        }

        @Override
        public boolean onFling(MotionEvent e1, @NonNull MotionEvent e2, float vx, float vy) {
            if (scaled || book == null) {
                return true;
            }
            // 放大着看图时拖动只是平移, 不翻页 (缩回整页或点两侧再翻)
            if (showing == SHOW_IMAGE && imageView.isZoomed()) {
                return true;
            }
            int min = ViewConfiguration.get(ReaderActivity.this).getScaledMinimumFlingVelocity() * 4;
            if (Math.abs(vx) > Math.abs(vy) * 1.5f && Math.abs(vx) > min) {
                // 往左滑 = 下一页 (像翻书); rtl 时反过来
                turn((vx < 0) != rtl ? 1 : -1);
            } else if (showing == SHOW_SCROLL && web != null) {
                flinger.fling(0, web.getScrollY(), 0, (int) -vy, 0, 0, 0, webMaxScroll());
                web.postOnAnimation(flingStep);
            }
            return true;
        }

        @Override
        public boolean onScaleBegin(@NonNull ScaleGestureDetector d) {
            scaled = true;
            return true;
        }

        @Override
        public boolean onScale(@NonNull ScaleGestureDetector d) {
            if (showing == SHOW_IMAGE) {
                imageView.zoomBy(d.getScaleFactor(), d.getFocusX(), d.getFocusY());
            }
            return true;
        }

        @Override
        public void onScaleEnd(@NonNull ScaleGestureDetector d) {
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (book == null) {
            // 书还没打开(或打开失败)时不响应翻页键, 避免 NPE
            return super.dispatchKeyEvent(event);
        }
        int keyCode = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        // 音量键翻页: 下 = 后一页, 上 = 前一页 (和阅读方向无关). 按下和抬起都要吃掉, 不然系统照样调音量
        if (volumeKeys && (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            if (down) {
                turn(keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ? 1 : -1);
            }
            return true;
        }
        // 外接键盘/遥控器
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (down) {
                    turn((keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) != rtl ? 1 : -1);
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_PAGE_DOWN:
            case KeyEvent.KEYCODE_SPACE:
                if (down) {
                    turn(1);
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_PAGE_UP:
                if (down) {
                    turn(-1);
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_MENU:
                if (down) {
                    showReaderMenu();
                }
                return true;
            default:
                return super.dispatchKeyEvent(event);
        }
    }

    // ---- 菜单 ----

    // 整本只有图片的书 (cbz / OPDS 页流) 没有可重排的文字, 字号对它没意义
    private boolean hasText() {
        return !Books.isCbz(book_uri) && !(book instanceof OpdsBook);
    }

    private void showReaderMenu() {
        var labels = new ArrayList<String>();
        var actions = new ArrayList<Runnable>();
        labels.add(getString(R.string.menu_toc));
        actions.add(this::showTocDialog);
        labels.add(getString(R.string.menu_jump));
        actions.add(this::showJumpDialog);
        if (hasText()) {
            labels.add(getString(R.string.menu_zoom));
            actions.add(this::showZoomDialog);
        }
        labels.add(getString(R.string.menu_theme, getString(NovelStyle.THEME_NAMES[theme])));
        actions.add(this::nextTheme);
        labels.add(getString(R.string.menu_direction, getString(rtl ? R.string.dir_rtl : R.string.dir_ltr)));
        actions.add(() -> {
            rtl = !rtl;
            Database.getInstance(this).getDatabase().set_rtl(resource_id, book_uri, rtl);
            Toast.makeText(this, rtl ? R.string.switched_rtl : R.string.switched_ltr, Toast.LENGTH_SHORT).show();
        });
        labels.add(getString(R.string.layout_page_num, getString(showPage ? R.string.on : R.string.off)));
        actions.add(() -> {
            showPage = !showPage;
            prefs.edit().putBoolean("pad_show_page", showPage).apply();
            pageView.setVisibility(showPage ? View.VISIBLE : View.GONE);
        });
        labels.add(getString(R.string.menu_volume_keys, getString(volumeKeys ? R.string.on : R.string.off)));
        actions.add(() -> {
            volumeKeys = !volumeKeys;
            prefs.edit().putBoolean("pad_volume_keys", volumeKeys).apply();
        });
        // 标题带上当前进度: 页码默认不常驻显示, 想看读到哪了点一下中间就有
        var name = Books.stripExt(book_uri.substring(book_uri.lastIndexOf('/') + 1));
        new AlertDialog.Builder(this)
                .setTitle(progressText() + "  ·  " + name)
                .setItems(labels.toArray(new String[0]), (dialog, which) -> actions.get(which).run())
                .show();
    }

    private void showTocDialog() {
        var toc = book.toc();
        if (toc.isEmpty()) {
            Toast.makeText(this, R.string.no_toc, Toast.LENGTH_SHORT).show();
            return;
        }
        var titles = new String[toc.size()];
        int current = 0;
        for (int i = 0; i < toc.size(); i++) {
            titles[i] = toc.get(i).title;
            if (toc.get(i).page <= page) {
                current = i;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.menu_toc)
                .setSingleChoiceItems(titles, current, (dialog, which) -> {
                    page = toc.get(which).page;
                    notifyPageChanged(0);
                    dialog.dismiss();
                })
                .show();
    }

    private void showJumpDialog() {
        var view = LayoutInflater.from(this).inflate(R.layout.dialog_seek, null);
        TextView label = view.findViewById(R.id.seek_label);
        SeekBar bar = view.findViewById(R.id.seek_bar);
        final int total = book.total_pages();
        bar.setMax(Math.max(0, total - 1));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                label.setText(getString(R.string.page, progress + 1, total));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        bar.setProgress(page);
        label.setText(getString(R.string.page, page + 1, total));
        new AlertDialog.Builder(this)
                .setTitle(R.string.menu_jump)
                .setView(view)
                .setPositiveButton(R.string.jump, (dialog, which) -> {
                    page = bar.getProgress();
                    notifyPageChanged(0);
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // 菜单里点一次切到下一个主题, 末尾回到日间. 图片页只换底色, WebView 里的页要带着新配色重排
    private void nextTheme() {
        theme = (theme + 1) % NovelStyle.THEME_BG.length;
        prefs.edit().putInt("novel_theme", theme).apply();
        applyBackground();
        if (showing != SHOW_IMAGE) {
            notifyPageChanged(currentRatio());
        }
    }

    private void showZoomDialog() {
        int saved = prefs.getInt("novel_text_zoom", 100);
        var zooms = NovelStyle.TEXT_ZOOMS;
        var labels = new String[zooms.length];
        int current = 2; // 默认 100%
        for (int i = 0; i < zooms.length; i++) {
            labels[i] = zooms[i] + "%";
            if (zooms[i] == saved) {
                current = i;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.menu_zoom)
                .setSingleChoiceItems(labels, current, (dialog, which) -> {
                    prefs.edit().putInt("novel_text_zoom", zooms[which]).apply();
                    // 先记住比例再改字号, 重新渲染后按比例回到原位置 (改字号会重排, 像素位置不可信)
                    int ratio = currentRatio();
                    if (web != null) {
                        web.getSettings().setTextZoom(zooms[which]);
                    }
                    if (showing != SHOW_IMAGE) {
                        notifyPageChanged(ratio);
                    }
                    dialog.dismiss();
                })
                .show();
    }
}
