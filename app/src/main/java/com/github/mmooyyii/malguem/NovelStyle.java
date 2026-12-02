package com.github.mmooyyii.malguem;

import java.util.Locale;

// 文字页排版里两个界面都要用的东西: 阅读主题和章内分页脚本.
// 电视的 NovelActivity 和平板的 ReaderActivity 共用这一份, 免得那几段踩过坑的 CSS/JS 各抄一遍再各自走样
final class NovelStyle {

    private NovelStyle() {
    }

    // 阅读主题: 日间 / 夜间 / 护眼(sepia) / 纯黑(OLED 上黑像素不发光) / 低对比(深灰底+灰字, 减轻散光的光晕感).
    // 日间不注入样式, 保留 epub 自带配色; 其余全部 !important, 不管 epub 自带 css 在前在后都能盖住
    static final int[] THEME_NAMES = {
            R.string.theme_light, R.string.theme_dark, R.string.theme_sepia, R.string.theme_black, R.string.theme_low_contrast};
    static final int[] THEME_BG = {0xFFFFFFFF, 0xFF121212, 0xFFF4ECD8, 0xFF000000, 0xFF2E2E2E};
    private static final String[] THEME_CSS = {
            "",
            themeCss("#121212", "#c9c9c9", "#8ab4f8", "#3a3a3a", "0.85"),
            themeCss("#f4ecd8", "#5b4636", "#8b5a2b", "#d8c8a8", "1"),
            themeCss("#000000", "#b0b0b0", "#8ab4f8", "#2a2a2a", "0.8"),
            themeCss("#2e2e2e", "#a8a8a8", "#9ab0d0", "#4a4a4a", "0.85"),
    };

    static final int[] TEXT_ZOOMS = {75, 90, 100, 115, 130, 150, 175, 200};

    private static String themeCss(String bg, String fg, String link, String border, String imgOpacity) {
        return "<style>"
                + "html,body{background:" + bg + " !important;color:" + fg + " !important}"
                + "body *{background-color:transparent !important;color:" + fg + " !important;border-color:" + border + " !important}"
                + "a{color:" + link + " !important}"
                + "img,svg,video{opacity:" + imgOpacity + "}"
                + "</style>";
    }

    // 存的主题下标可能越界 (降级安装/手改配置), 越界就回日间
    static int validTheme(int theme) {
        return theme < 0 || theme >= THEME_BG.length ? 0 : theme;
    }

    // 注入样式到 </head> 前 (没有 head 就拼在最前面): 图片尺寸约束 + 主题色.
    // 图片必须限制在一屏内 —— 多列分页下超过列高的图会被生生切断, 且会把分页算歪
    static String decorate(String html, int theme) {
        var css = new StringBuilder("<style>img,svg{max-width:100% !important;max-height:100vh !important}</style>");
        css.append(THEME_CSS[theme]);
        int i = html.toLowerCase().indexOf("</head>");
        if (i >= 0) {
            return html.substring(0, i) + css + html.substring(i);
        }
        return css + html;
    }

    // ---- 章内翻页 ----
    // 用 CSS 多列把正文流成"一列一屏", 翻页就是横向移一屏; 断行交给浏览器, 不会把文字切成半行.
    // 全靠 JS 在加载完成后设置, 不改 HTML 结构 (epub 的 html 五花八门, 硬塞标签容易出岔子).
    // 返回的页数 <=0 表示这台设备没按多列排出来 (老 WebView), 调用方退回上下滚动, 不至于没法读
    private static final int PAGER_PAD = 28; // 左右留白 (css px)
    private static final int PAGER_GAP = 56; // 列间距, 也就是翻页时相邻两屏之间的空隙

    // 建立分页并返回总页数; 返回 0 表示没分成
    private static final String PAGER_INIT =
            "(function(){try{"
                    + "var b=document.body,d=document.documentElement;"
                    + "if(!b){return 0}"
                    + "var pad=%1$d,gap=%2$d,colW=window.innerWidth-pad*2;"
                    + "if(colW<=0){return 0}"
                    + "b.style.margin='0';b.style.padding='0 '+pad+'px';"
                    + "b.style.boxSizing='border-box';b.style.height='100vh';"
                    + "b.style.columnWidth=colW+'px';b.style.columnGap=gap+'px';b.style.columnFill='auto';"
                    // 只有根元素能设 overflow:hidden (防止整页滚动). body 千万不能设:
                    // 多列排版下第二列往后全在 body 的溢出区里, body 一旦 hidden 就把它们裁掉了,
                    // 而翻页正是用 transform 把这些列平移进视口 —— 移过来的是已被裁掉的区域, 于是第一页
                    // 正常、往后每页全白. 在 Chrome 上复现并确认过 (同 Blink 内核)
                    + "d.style.overflow='hidden';"
                    // 单独成合成层: 翻页只是移动图层, 不用每次重新栅格化整个 body
                    + "b.style.willChange='transform';b.style.transform='translateX(0)';b.style.transition='none';"
                    + "window.__step=colW+gap;"
                    // 末列不带 gap, 补一个再除, 否则最后一页会被算漏
                    + "return Math.max(1,Math.round((b.scrollWidth+gap)/window.__step));"
                    + "}catch(e){return 0}})()";

    // 用 transform 平移而不是 scrollLeft: 根元素设了 overflow:hidden 后, 有的 WebView 会无视
    // scrollLeft; transform 是纯变换, 不依赖滚动容器. body 的左 padding 一起平移, 每翻一屏
    // 正好让下一列的左边缘落到原来 padding 的位置, 留白保持一致.
    // %2$s 是过渡: 翻页带一段短滑动, 加载后恢复位置时用 none 直接到位
    private static final String PAGER_GO =
            "(function(){try{var b=document.body;b.style.transition='%2$s';"
                    + "b.style.transform='translateX('+(-(%1$d*(window.__step||0)))+'px)';"
                    + "return 1}catch(e){return 0}})()";
    private static final String PAGER_SLIDE = "transform 180ms ease-out";

    // 建立分页的脚本, evaluateJavascript 的返回值是总页数
    static String pagerInit() {
        return String.format(Locale.US, PAGER_INIT, PAGER_PAD, PAGER_GAP);
    }

    // 跳到章内第 page 页的脚本
    static String pagerGo(int page, boolean animate) {
        return String.format(Locale.US, PAGER_GO, page, animate ? PAGER_SLIDE : "none");
    }

    // evaluateJavascript 回传的是 json 字面量, 拿不到数就当分页失败
    static int parseJsInt(String value) {
        if (value == null) {
            return 0;
        }
        try {
            return (int) Double.parseDouble(value.replace("\"", "").trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
