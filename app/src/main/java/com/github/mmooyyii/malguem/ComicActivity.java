package com.github.mmooyyii.malguem;


import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import java.io.ByteArrayInputStream;
import java.text.DecimalFormat;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;


public class ComicActivity extends AppCompatActivity {

    // 预取任务: 把 [from, to) 的页面字节拉进缓存, 并把紧接着的那一屏 (前 decodeCount 页) 提前解码成位图
    private static final class Prefetch {
        final int from, to, decodeCount, paneW, paneH, fit;

        Prefetch(int from, int to, int decodeCount, int paneW, int paneH, int fit) {
            this.from = from;
            this.to = to;
            this.decodeCount = decodeCount;
            this.paneW = paneW;
            this.paneH = paneH;
            this.fit = fit;
        }
    }

    // 提前解码好的页. 位图只对解码时的栏尺寸和适配方式有效, 换了布局就不能用
    private static final class Decoded {
        final android.graphics.Bitmap bitmap;
        final int paneW, paneH, fit;

        Decoded(android.graphics.Bitmap bitmap, int paneW, int paneH, int fit) {
            this.bitmap = bitmap;
            this.paneW = paneW;
            this.paneH = paneH;
            this.fit = fit;
        }
    }

    private final BlockingQueue<Prefetch> taskQueue = new LinkedBlockingQueue<>();
    // 页码 -> 提前解码好的位图. 预取线程放, 翻页时加载线程取 (remove 是原子的, 取走即独占)
    private final java.util.concurrent.ConcurrentHashMap<Integer, Decoded> predecoded =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newFixedThreadPool(1);
    // 当前页的加载放到这个线程, 避免在 UI 线程上做网络 IO 造成 ANR
    private final ExecutorService loadExecutor = Executors.newSingleThreadExecutor();

    // 左右两栏. 每栏里有一个原生图片视图, 外加一个按需创建的 WebView (见 Pane)
    private Pane left;
    private Pane right;
    // 当前接上下键的那一栏 (栏内滚到头会按阅读顺序换到另一栏)
    private Pane active;
    private int paneBg = 0xFFF5F0E6;

    private TextView pageView;
    private android.widget.ProgressBar pageLoading;
    private View pageMask;
    // 本次翻页还有几栏没渲染就绪; 两栏都到齐才揭遮罩
    private int pendingRender = 0;
    // 每次翻页递增: 连续快翻时用它丢弃上一页的迟到回调, 否则刚盖上的遮罩会被旧回调揭掉
    private int pageGeneration = 0;
    Book epub_book;
    int epub_book_page;
    int resource_id;
    boolean rtl; // 从右到左阅读(日漫): 先读右栏再读左栏, 左键前进; 按书存在 epub 表
    boolean single; // 单页模式: 一屏只放一页 (跨页大图/横版漫画用); 按书存在 epub 表
    ComicLayout layout = new ComicLayout(); // 布局配置 (适配/边距/背景/错位/页码), 按书存 epub.layout_json

    String book_uri;

    ResourceInterface client;

    private AlertDialog progressDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_comic);
        Fullscreen.apply(this);
        pageView = findViewById(R.id.pageNumberTextView);
        pageLoading = findViewById(R.id.pageLoading);
        pageMask = findViewById(R.id.pageMask);
        left = new Pane(findViewById(R.id.comicLeft));
        right = new Pane(findViewById(R.id.comicRight));
        active = left;
        var intent = getIntent();
        resource_id = intent.getIntExtra("resource_id", 1);
        book_uri = intent.getStringExtra("book_uri");
        client = ResourceInterface.from_json(intent.getStringExtra("client"));
        LayoutInflater inflater = LayoutInflater.from(this);
        var dialogView = inflater.inflate(R.layout.progress_bar, null);
        // 创建 AlertDialog 并设置自定义布局
        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setView(dialogView);
        builder.setCancelable(false);
        progressDialog = builder.create();
        new OpenEpub(dialogView).executeTask();

        executor.submit(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {  // 检查中断状态
                    var n = taskQueue.take();
                    try {
                        // 先只拉下一屏并解码好 (往前翻最可能马上用到, 到时直接换位图), 再去拉剩下的预取窗口
                        int next = Math.min(n.from + n.decodeCount, n.to);
                        epub_book.prepare(n.from, next);
                        for (int p = n.from; p < next; p++) {
                            var bmp = PageImageView.decode(epub_book.pageImage(p), n.paneW, n.paneH, n.fit);
                            if (bmp != null) {
                                var old = predecoded.put(p, new Decoded(bmp, n.paneW, n.paneH, n.fit));
                                if (old != null) {
                                    old.bitmap.recycle();
                                }
                            }
                        }
                        epub_book.prepare(n.from, n.to);
                    } catch (Exception | OutOfMemoryError ignore) {
                        // 预取失败不算错, 翻到那页时还会正常加载
                    }
                }
            } catch (InterruptedException e) {
                // 线程被中断时自动退出循环
                Thread.currentThread().interrupt();  // 重置中断标志
            }
        });
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            Fullscreen.apply(this); // 阅读菜单关掉后系统栏可能被放回来, 重新藏一次
        }
    }

    @Override
    protected void onPause() {
        // 在 onPause 保存进度, 覆盖 HOME 键/进程回收等非返回键的退出路径; 开书失败时 epub_book 为 null 则跳过
        if (epub_book != null) {
            var db = Database.getInstance(this).getDatabase();
            db.save_history(resource_id, book_uri, epub_book.total_pages(), epub_book_page, 0);
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        loadExecutor.shutdownNow();
        // 先停动画再销毁视图, 避免动画回调摸已销毁的 view
        left.destroy();
        right.destroy();
        for (var d : predecoded.values()) {
            d.bitmap.recycle();
        }
        predecoded.clear();
        super.onDestroy();
    }

    // 一栏 = 一个原生图片视图 + 一个按需创建的 WebView, 同一时刻只露一个.
    // 纯图片的页 (cbz / OPDS 页流) 解码成位图走原生视图; html 页 (epub) 和原生解不了的图走 WebView.
    // WebView 第一次用到才建: 整本都是图片的书全程不会创建它, 省掉两个 WebView 加渲染进程的内存
    private final class Pane {
        final ViewGroup box;
        final PageImageView image;
        final SmoothScroller imageScroller;
        WebView web;
        SmoothScroller webScroller;
        boolean showingImage = true;

        Pane(ViewGroup box) {
            this.box = box;
            image = new PageImageView(ComicActivity.this);
            box.addView(image, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            imageScroller = new SmoothScroller(image, image::maxScrollY);
            image.setOnScrollChangeListener((v, x, y, oldX, oldY) -> onPaneScrolled(this, v, y, oldY));
        }

        WebView web() {
            if (web == null) {
                web = new WebView(ComicActivity.this);
                var webSettings = web.getSettings();
                webSettings.setLoadWithOverviewMode(true);
                webSettings.setAllowFileAccess(true);
                webSettings.setAllowContentAccess(true);
                webSettings.setUseWideViewPort(true);
                web.setBackgroundColor(paneBg);
                web.setOnScrollChangeListener((v, x, y, oldX, oldY) -> onPaneScrolled(this, v, y, oldY));
                box.addView(web, 0, new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                webScroller = new SmoothScroller(web);
            }
            return web;
        }

        // 当前露出来的那个视图, 滚动/焦点都对它操作
        View view() {
            return showingImage ? image : web;
        }

        SmoothScroller scroller() {
            return showingImage ? imageScroller : webScroller;
        }

        // bmp 为 null 就是把这一栏清空
        void showImage(android.graphics.Bitmap bmp) {
            showingImage = true;
            image.setPage(bmp, layout.fit);
            image.setVisibility(View.VISIBLE);
            if (web != null) {
                web.setVisibility(View.INVISIBLE);
            }
        }

        void showWeb() {
            web().setVisibility(View.VISIBLE);
            showingImage = false;
            image.setVisibility(View.GONE);
            image.setPage(null, layout.fit);
        }

        void cancel() {
            imageScroller.cancel();
            if (webScroller != null) {
                webScroller.cancel();
            }
        }

        void stopCruise() {
            imageScroller.stopCruise();
            if (webScroller != null) {
                webScroller.stopCruise();
            }
        }

        void setBackground(int bg) {
            image.setBackgroundColor(bg);
            if (web != null) {
                web.setBackgroundColor(bg);
            }
        }

        void destroy() {
            cancel();
            image.setPage(null, layout.fit);
            if (web == null) {
                return;
            }
            // 规范销毁 WebView 以释放其 native 内存 (取代原来独立进程+killProcess 的做法)
            box.removeView(web);
            web.stopLoading();
            web.loadUrl("about:blank");
            web.removeAllViews();
            web.destroy();
            web = null;
        }
    }

    private void setActive(Pane pane) {
        active = pane;
        pane.view().requestFocus();
    }

    // 先读栏滚到底 -> 换到后读栏; 后读栏滚回顶 -> 换回先读栏 (rtl 时先读栏是右栏; 单页模式没有第二栏)
    // (canScrollVertically 比 contentHeight*scale 的算术判断可靠)
    private void onPaneScrolled(Pane pane, View v, int scrollY, int oldScrollY) {
        if (single || v != pane.view()) {
            return;
        }
        var first = rtl ? right : left;
        var second = rtl ? left : right;
        if (pane == first && scrollY > oldScrollY && !v.canScrollVertically(1)) {
            setActive(second);
        } else if (pane == second && scrollY < oldScrollY && !v.canScrollVertically(-1)) {
            setActive(first);
        }
    }

    // 外边距与半个中缝 (px), 随布局配置的"边距"档位变
    private int[] margins() {
        float d = getResources().getDisplayMetrics().density;
        if (layout.margin == 0) {
            return new int[]{(int) (8 * d), (int) (4 * d)};
        }
        if (layout.margin == 2) {
            return new int[]{(int) (48 * d), (int) (32 * d)};
        }
        return new int[]{(int) (24 * d), (int) (12 * d)};
    }

    // 应用布局配置: 边距/背景/页码可见性 (适配方式与错位在渲染时生效); 打开成功与配置变更时调用
    private void applyLayout() {
        var m = margins();
        final int outer = m[0];
        final int gap = m[1]; // 半个中缝
        var lp = (ViewGroup.MarginLayoutParams) left.box.getLayoutParams();
        lp.setMarginStart(outer);
        lp.setMarginEnd(single ? outer : gap);
        left.box.setLayoutParams(lp);
        var rp = (ViewGroup.MarginLayoutParams) right.box.getLayoutParams();
        rp.setMarginStart(gap);
        rp.setMarginEnd(outer);
        right.box.setLayoutParams(rp);
        int bg = layout.bg == 2 ? 0xFF000000 : layout.bg == 1 ? 0xFF1E1E1E : 0xFFF5F0E6;
        paneBg = bg;
        findViewById(R.id.comicRoot).setBackgroundColor(bg);
        left.setBackground(bg);
        right.setBackground(bg);
        // 遮罩必须和背景同色, 不然揭开那一下会看见色块
        pageMask.setBackgroundColor(bg);
        pageView.setVisibility(layout.showPage ? View.VISIBLE : View.GONE);
    }

    // 按布局配置注入样式: 背景色所有模式都注入 (盖过书内白底); 适应宽度把图片拉满屏宽, 适应整页把图片限制在一屏内
    private String decorate(String html) {
        String bg = layout.bg == 2 ? "#000000" : layout.bg == 1 ? "#1e1e1e" : "#f5f0e6";
        var head = new StringBuilder();
        // 两种适配都按设备宽度排版; 不加视口的话 WebView 按 980px 宽的虚拟视口缩放, 窄图铺不满屏
        head.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"/>");
        head.append("<style>html,body{background:").append(bg).append(" !important}");
        if (layout.fit == 0) {
            head.append("img,image{display:block;width:100% !important;height:auto !important;max-width:none !important;max-height:none !important}")
                    .append("svg{width:100% !important;height:auto !important}");
        } else {
            head.append("body{margin:0;display:flex;align-items:center;justify-content:center;min-height:100vh}")
                    .append("img,image{max-width:100% !important;max-height:100vh !important;width:auto !important;height:auto !important}")
                    .append("svg{width:100% !important;height:100vh !important}");
        }
        head.append("</style>");
        int i = html.toLowerCase().indexOf("</head>");
        if (i >= 0) {
            return html.substring(0, i) + head + html.substring(i);
        }
        return head + html;
    }

    // onReady 在这一栏首帧提交时回调 (主线程), 调用方据此决定何时揭遮罩
    public void show_new_page(WebView view, String html, Runnable onReady) {
        html = decorate(html);
        view.scrollTo(0, 0);
        view.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                var req = Books.webPath(request.getUrl().getPath());
                if (req == null) {
                    return super.shouldInterceptRequest(view, request);
                }
                try {
                    var file = epub_book.GetResource(req);
                    var type = epub_book.GetMediaType(req);
                    return new WebResourceResponse(type, "UTF-8", new ByteArrayInputStream(file));
                } catch (Exception e) {
                    return super.shouldInterceptRequest(view, request);
                }
            }

            @Override
            public void onPageCommitVisible(WebView view, String url) {
                // 首帧已提交, 这一栏可以见人了 (比 onPageFinished 更贴近"画出来了")
                onReady.run();
            }
        });
        view.loadDataWithBaseURL("file:///android_asset/", html, "text/html", "UTF-8", null);
    }

    // 把一页放进一栏: 有位图走原生视图 (同步换上, 不用等), 否则有 html 走 WebView (异步, 记进 pendingRender),
    // 都没有 (末尾凑不满一屏两页) 就清空这一栏避免残留上一页
    private void render(Pane pane, android.graphics.Bitmap bmp, String html, int gen) {
        if (bmp == null && html != null) {
            pendingRender++;
            pane.showWeb();
            show_new_page(pane.web(), html, () -> onRendered(gen));
        } else {
            pane.showImage(bmp);
        }
    }

    // 后台线程: 这一页能原生显示就解成位图, 不能就返回 null (调用方改用 html + WebView)
    private android.graphics.Bitmap decodePage(int page, int total, int paneW, int paneH, int fit) {
        if (page >= total) {
            return null;
        }
        // 预取线程已经解好了就直接拿; 尺寸或适配方式对不上 (中途改过布局) 的作废
        var ready = predecoded.remove(page);
        if (ready != null) {
            if (ready.paneW == paneW && ready.paneH == paneH && ready.fit == fit) {
                return ready.bitmap;
            }
            ready.bitmap.recycle();
        }
        try {
            return PageImageView.decode(epub_book.pageImage(page), paneW, paneH, fit);
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }

    // 一栏渲染就绪; 都到齐才揭遮罩. gen 对不上说明是上一页的迟到回调, 直接丢掉
    private void onRendered(int gen) {
        if (gen != pageGeneration) {
            return;
        }
        if (--pendingRender <= 0) {
            pageMask.setVisibility(View.GONE);
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (epub_book == null) {
            // 书还没打开(或打开失败)时不响应翻页键, 避免 NPE
            return super.dispatchKeyEvent(event);
        }
        int keyCode = event.getKeyCode();
        int action = event.getAction();
        if (action == KeyEvent.ACTION_DOWN
                && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_MENU)) {
            showReaderMenu();
            return true;
        }
        // 上下键: 短按平滑滚一屏, 长按匀速巡航, 松手滑停; 栏内到头再按则切到另一栏
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            int dir = keyCode == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : -1;
            var pane = (!single && active == right) ? right : left;
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    if (pane.view().canScrollVertically(dir)) {
                        pane.scroller().pageScroll(dir);
                    } else {
                        switchColumn(pane, dir);
                    }
                } else {
                    pane.scroller().startCruise(dir);
                }
            } else if (action == KeyEvent.ACTION_UP) {
                // 长按期间可能已被滚动监听换到另一栏, 两个都停
                left.stopCruise();
                right.stopCruise();
            }
            return true;
        }
        if (action == KeyEvent.ACTION_DOWN
                && (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            // rtl 时页序从右往左, 左键是前进; 单页模式一次走 1 页
            boolean forward = (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) != rtl;
            int step = single ? 1 : 2;
            if (forward) {
                epub_book_page = Math.max(0, Math.min(epub_book.total_pages() - step, epub_book_page + step));
            } else {
                epub_book_page = Math.max(0, epub_book_page - step);
            }
            notifyPageChanged();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    // 栏内滚到头再按方向键: 按阅读顺序切到另一栏 (rtl 时先读栏是右栏); 单页模式没有第二栏
    private void switchColumn(Pane focused, int dir) {
        if (single) {
            return;
        }
        var first = rtl ? right : left;
        var second = rtl ? left : right;
        if (dir > 0 && focused == first) {
            setActive(second);
        } else if (dir < 0 && focused == second) {
            setActive(first);
        }
    }

    // OK/菜单键呼出的阅读菜单
    private void showReaderMenu() {
        String[] all = {
                getString(R.string.menu_toc),
                getString(R.string.menu_jump),
                getString(R.string.menu_direction, getString(rtl ? R.string.dir_rtl : R.string.dir_ltr)),
                getString(R.string.menu_single, getString(single ? R.string.on : R.string.off)),
                getString(R.string.menu_layout),
                getString(R.string.menu_to_novel),
        };
        // cbz 里只有图片, 没有可重排的文字流, 去掉最后一项"切换为小说模式"
        String[] items = Books.isCbz(book_uri) ? java.util.Arrays.copyOf(all, all.length - 1) : all;
        new AlertDialog.Builder(this)
                .setItems(items, (dialog, which) -> {
                    var db = Database.getInstance(this).getDatabase();
                    if (which == 0) {
                        showTocDialog();
                    } else if (which == 1) {
                        showJumpDialog();
                    } else if (which == 2) {
                        rtl = !rtl;
                        db.set_rtl(resource_id, book_uri, rtl);
                        Toast.makeText(this, rtl ? R.string.switched_rtl : R.string.switched_ltr, Toast.LENGTH_SHORT).show();
                        notifyPageChanged();
                    } else if (which == 3) {
                        single = !single;
                        db.set_single_page(resource_id, book_uri, single);
                        applyLayout();
                        notifyPageChanged();
                    } else if (which == 4) {
                        showLayoutMenu();
                    } else {
                        switchToNovel();
                    }
                })
                .show();
    }

    // 布局设置二级菜单: 点一项就轮换它的值, 立即生效并落库, 然后重开菜单便于连续调整
    private void showLayoutMenu() {
        String[] items = {
                getString(R.string.layout_fit, getString(layout.fit == 1 ? R.string.fit_page : R.string.fit_width)),
                getString(R.string.layout_margin, getString(layout.margin == 0 ? R.string.margin_tight
                        : layout.margin == 2 ? R.string.margin_loose : R.string.margin_normal)),
                getString(R.string.layout_bg, getString(layout.bg == 2 ? R.string.bg_black
                        : layout.bg == 1 ? R.string.bg_gray : R.string.bg_paper)),
                getString(R.string.layout_shift, getString(layout.shift ? R.string.on : R.string.off)),
                getString(R.string.layout_page_num, getString(layout.showPage ? R.string.on : R.string.off)),
        };
        new AlertDialog.Builder(this)
                .setTitle(R.string.menu_layout)
                .setItems(items, (dialog, which) -> {
                    if (which == 0) {
                        layout.fit = layout.fit == 1 ? 0 : 1;
                    } else if (which == 1) {
                        layout.margin = (layout.margin + 1) % 3;
                    } else if (which == 2) {
                        layout.bg = (layout.bg + 1) % 3;
                    } else if (which == 3) {
                        layout.shift = !layout.shift;
                    } else {
                        layout.showPage = !layout.showPage;
                    }
                    var db = Database.getInstance(this).getDatabase();
                    db.set_layout(resource_id, book_uri, layout.to_json());
                    applyLayout();
                    notifyPageChanged();
                    showLayoutMenu();
                })
                .setNegativeButton(R.string.close, null)
                .show();
    }

    // 阅读中切换为小说模式: 记住选择, 在同一页起 NovelActivity 顶替自己.
    // 自己 finish 前 onPause 会先保存进度, 新 Activity 的 onCreate 在其之后, 读到的是最新页码
    private void switchToNovel() {
        var db = Database.getInstance(this).getDatabase();
        db.set_view_type(resource_id, book_uri, 1); // 1 = 小说
        var intent = new Intent(this, NovelActivity.class);
        intent.putExtra("resource_id", resource_id);
        intent.putExtra("book_uri", book_uri);
        intent.putExtra("client", getIntent().getStringExtra("client"));
        startActivity(intent);
        finish();
    }

    private void showTocDialog() {
        var toc = epub_book.toc();
        if (toc.isEmpty()) {
            Toast.makeText(this, R.string.no_toc, Toast.LENGTH_SHORT).show();
            return;
        }
        var titles = new String[toc.size()];
        int current = 0;
        for (int i = 0; i < toc.size(); i++) {
            titles[i] = toc.get(i).title;
            if (toc.get(i).page <= epub_book_page) {
                current = i;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.menu_toc)
                .setSingleChoiceItems(titles, current, (dialog, which) -> {
                    epub_book_page = toc.get(which).page;
                    notifyPageChanged();
                    dialog.dismiss();
                })
                .show();
    }

    private void showJumpDialog() {
        var view = LayoutInflater.from(this).inflate(R.layout.dialog_seek, null);
        TextView label = view.findViewById(R.id.seek_label);
        SeekBar bar = view.findViewById(R.id.seek_bar);
        final int total = epub_book.total_pages();
        bar.setMax(Math.max(0, total - 1));
        bar.setKeyProgressIncrement(Math.max(1, total / 100));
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
        bar.setProgress(epub_book_page);
        label.setText(getString(R.string.page, epub_book_page + 1, total));
        new AlertDialog.Builder(this)
                .setTitle(R.string.menu_jump)
                .setView(view)
                .setPositiveButton(R.string.jump, (dialog, which) -> {
                    epub_book_page = bar.getProgress();
                    notifyPageChanged();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void notifyPageChanged() {
        final int total = epub_book.total_pages();
        int p = Math.max(0, Math.min(epub_book_page, total - 1));
        // 对页对齐: 错位修正开启时第 1 页单独成屏, 配对从第 2 页开始 (跨页图才能拼到同一屏)
        if (!single && total > 0) {
            int parity = layout.shift ? 1 : 0;
            p = p < parity ? 0 : p - ((p - parity) % 2);
        }
        final int firstPage = p;
        epub_book_page = firstPage;
        final boolean lonelyCover = !single && layout.shift && firstPage == 0;
        final boolean two = !single && !lonelyCover;
        final int secondPage = firstPage + 1;
        // 翻页时停掉栏内滚动动画, 别和新页渲染打架
        left.cancel();
        right.cancel();
        // 页面图片要从网络拉时会卡一下, 转个圈让人知道在加载 (调用方都在主线程)
        pageLoading.setVisibility(View.VISIBLE);
        // 丢弃还在排队的过时预取区间, 把带宽让给当前页 (预取和当前页共享 WebDAV 连接池,
        // 快速翻页时排队的旧预取会让当前页请求等在后面); 正在执行的那个没法打断, 至多滞后一个
        taskQueue.clear();
        // 一栏的显示尺寸, 解码时按它降采样. 自己算而不是量视图: 单页/双栏切换要到下面换内容时才生效,
        // 这会儿量到的还是切换前的宽度
        View root = findViewById(R.id.comicRoot);
        var dm = getResources().getDisplayMetrics();
        int rootW = root.getWidth() > 0 ? root.getWidth() : dm.widthPixels;
        final int paneH = root.getHeight() > 0 ? root.getHeight() : dm.heightPixels;
        var m = margins();
        final int paneW = Math.max(1, single ? rootW - 2 * m[0] : (rootW - 2 * m[0] - 2 * m[1]) / 2);
        final int fit = layout.fit;
        loadExecutor.execute(() -> {
            try {
                epub_book.prepare(firstPage, Math.min(firstPage + (two ? 2 : 1), total));
            } catch (Exception ignore) {
            }
            // 能原生显示的页解成位图; 解不了的 (epub 的 html 页, 动图, 超长图...) 拿 html 交给 WebView
            final var firstBmp = decodePage(firstPage, total, paneW, paneH, fit);
            final var secondBmp = two ? decodePage(secondPage, total, paneW, paneH, fit) : null;
            final String firstHtml = firstBmp == null && firstPage < total ? epub_book.page(firstPage) : null;
            final String secondHtml = two && secondBmp == null && secondPage < total ? epub_book.page(secondPage) : null;
            // 剩下没用上的提前解码结果 (往回翻/跳页了) 清掉, 别攒着占内存
            for (var key : predecoded.keySet()) {
                var stale = predecoded.remove(key);
                if (stale != null) {
                    stale.bitmap.recycle();
                }
            }
            runOnUiThread(() -> {
                if (isDestroyed()) {
                    if (firstBmp != null) {
                        firstBmp.recycle();
                    }
                    if (secondBmp != null) {
                        secondBmp.recycle();
                    }
                    return;
                }
                pageLoading.setVisibility(View.GONE);
                final int gen = ++pageGeneration;
                pendingRender = 0;
                if (single) {
                    // 单页模式: 右栏隐藏, 左栏占满整屏
                    right.box.setVisibility(View.GONE);
                    render(left, firstBmp, firstHtml, gen);
                    setActive(left);
                } else {
                    right.box.setVisibility(View.VISIBLE);
                    // 阅读顺序里的第一页: 常规放左栏, rtl(日漫) 放右栏
                    var firstPane = rtl ? right : left;
                    var secondPane = rtl ? left : right;
                    render(firstPane, firstBmp, firstHtml, gen);
                    render(secondPane, secondBmp, secondHtml, gen);
                    setActive(firstPane);
                }
                if (pendingRender > 0) {
                    // 有栏走 WebView: 它是异步渲染, 两栏完成时刻对不齐, 不遮会看到一边先换一边后换,
                    // 像多翻了一页. 盖住等到齐再揭 (loadData 也是异步的, 这里盖上赶得及)
                    pageMask.setVisibility(View.VISIBLE);
                    // 兜底: 渲染回调万一不来 (渲染进程异常等), 别让遮罩一直盖着整屏
                    pageMask.postDelayed(() -> {
                        if (gen == pageGeneration) {
                            pageMask.setVisibility(View.GONE);
                        }
                    }, 1500);
                } else {
                    // 两栏都是位图, 同一帧里一起换上, 用不着遮罩
                    pageMask.setVisibility(View.GONE);
                }
                pageView.setText(getString(R.string.page, firstPage + 1, total));
                try {
                    // 漫画一页一张大图, 预取窗口 16 页 (慢链路上带宽闲着也是闲着, 挖深些抗快翻);
                    // 已缓存的页在 prepare 里会被跳过
                    prepare_pages(16, paneW, paneH, fit);
                } catch (InterruptedException ignore) {
                }
            });
        });
    }

    private void prepare_pages(int n, int paneW, int paneH, int fit) throws InterruptedException {
        int step = single ? 1 : 2;
        var from = Math.min(epub_book_page + step, epub_book.total_pages());
        var to = Math.min(epub_book_page + step + n, epub_book.total_pages());
        if (from < to) {
            taskQueue.put(new Prefetch(from, to, step, paneW, paneH, fit));
        }
    }

    private class OpenEpub {
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final DecimalFormat fmt = new DecimalFormat("0.000"); // 保留进度格式化
        private final TextView progressMessageTextView;

        public OpenEpub(android.view.View dialogView) {
            this.progressMessageTextView = dialogView.findViewById(R.id.message);
        }

        public void executeTask() {
            // 对应 onPreExecute
            handler.post(() -> {
                        progressDialog.show();
                        progressMessageTextView.setText(getString(R.string.opening_epub));
                    }
            );
            // 复用 loadExecutor, 不再每次开书新建一个从不 shutdown 的线程
            loadExecutor.execute(() -> {
                try {
                    LoadReadHistory();
                    var db = Database.getInstance(ComicActivity.this).getDatabase();
                    // 有持久化索引时 0 次网络往返完成开书 (epub / cbz 按后缀分派)
                    epub_book = Books.open(client.to_json(), book_uri, client, db);
                    handler.post(() -> {
                        if (isDestroyed()) {
                            return; // 活动已销毁时窗口已被系统回收, 再 dismiss 会抛 View not attached
                        }
                        progressDialog.dismiss();
                        applyLayout();
                        notifyPageChanged();
                    });
                } catch (Exception e) {
                    // 打开失败必须关掉不可取消的进度框并退出, 否则界面永久卡在转圈上
                    // (onDestroy 会 shutdownNow 中断打开过程, 也会走到这里, 所以同样要判 isDestroyed)
                    handler.post(() -> {
                        if (isDestroyed()) {
                            return;
                        }
                        progressDialog.dismiss();
                        Toast.makeText(ComicActivity.this,
                                getString(R.string.open_book_failed, Errors.describe(ComicActivity.this, e)),
                                Toast.LENGTH_LONG).show();
                        finish();
                    });
                }
            });
        }

        private void LoadReadHistory() {
            var db = Database.getInstance(ComicActivity.this).getDatabase();
            var info = db.get_epub_info(resource_id, book_uri);
            epub_book_page = info.current_page;
            rtl = info.rtl;
            single = info.single_page;
            layout = ComicLayout.from_json(info.layout_json);
        }
    }
}
