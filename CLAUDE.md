# malguem

Android TV 上看 epub 漫画/小说的阅读器, 所有操作可用遥控器完成; 另有一个安卓平板版 (触屏, 竖屏为主, 以本地目录为主), **平板版只给主人自用, 不发布** (CI 不构建, Release/Pages/release 分支里都没有它, 本地构建自己装).
纯 Java, 单 module (app), 无测试.

## 注意
每次改完代码, 自动 commit
我说发版就打 tag + push

## 本地构建

本机默认 JDK 是 Java 8, 构建必须显式指定环境变量:

```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@21 ANDROID_HOME=$HOME/Library/Android/sdk ./gradlew :app:assembleTvDebug :app:assemblePadDebug
```

- 必须用 openjdk@21: brew 的 `openjdk` 已升到 27, 当前 Gradle 不认 (报错只有一行 "27")
- Android SDK 装在 `~/Library/Android/sdk` (cmdline-tools + platform-35 + build-tools;35.0.0)
- 验证方式: 编译通过 + 真机 (没有单测框架). 平板版可用模拟器 `malguem_pad` (pixel_tablet, android-34 google_apis);
  `adb shell settings put system user_rotation 1` 转竖屏, 音量键/点击/滑动都能用 adb input 模拟 (双指缩放模拟不了)

## APK 体积

**死线 3.5MB** (主人定的). 当前电视版约 2.2MB, 平板版约 2.1MB, 余量充足. 改依赖或打包配置后用 `:app:assembleTvRelease :app:assemblePadRelease` 量一次
(本地没 keystore 也能出未签名包, 加签名约 +8KB).

- `org/bouncycastle/**` 在 `packaging.excludes` 里整体排除, 省 1.2MB —— **别加回来**.
  jcifs 声明了 bouncycastle 依赖但实际代码路径用不到, R8 已把它的类删得一个不剩 (dex 里引用数为 0),
  可 jar 内的 `.properties` 是资源, R8 管不着. 光 `pqc/crypto/picnic` 三张查找表就 1.21MB,
  是后量子签名算法的表, 和 SMB 加密毫无关系, 且随机数据压不动
- R8 full mode 已在 gradle.properties 关掉, 代价 +79KB, 换的是反射安全 (见下面 R8 那条坑)

## 发版与应用内 OTA 更新

发版流程: commit → 打 `v` 开头的 tag (如 `v1.5.0`) → push tag → GitHub Actions 构建电视版签名 APK, 创建 Release,
并自动把 malguem-tv.apk + version.json 发布到 GitHub Pages 与 release 分支 (jsDelivr 回源) —— 全程无手动步骤.
电视端更新源依次尝试: Pages → jsDelivr 三个域 → github → ghproxy 镜像 (大陆无代理时前几个通常有一个能通).
电视上用首页的"检查更新"按钮拉新版, 长按该按钮可设置自定义更新源 (主人要求不做隐式自动检查).

- 测试版: tag 名带 `-` (如 `v1.13.0-alpha.1`) 时 CI 只出一个 prerelease, 里面只有签名的 malguem-tv.apk,
  不传 version.json, 不发 release 分支和 Pages —— 所有更新源都不会指向它, 只能手动下载 `adb install -r`.
  用途是拿 CI 签名的包覆盖装到电视上自测 (本地没有发版密钥, debug 包盖不上去).
  装了测试版的电视点"检查更新"会提示正式版是"新版本" (只比字符串是否相同), 但 versionCode 更小装不上, 等下一个正式版即可
- `versionName` = tag 名, `versionCode` = CI run_number, 由 release.yml 的 env 注入; 本地构建默认 `dev`/1
- Release 资产用**固定文件名**: `malguem-tv.apk` 与 `version.json` (`{"tag":"..."}`);
  客户端走 `releases/latest/download/<固定名>` 这个 GitHub 固定重定向 URL, 不依赖 api.github.com
- 更新逻辑在 `AppUpdater.java`; `SOURCES` 数组是"直连 → ghproxy 镜像"候选源, 依次尝试, 镜像失效在那里换域名
- 下载完必须校验包里的 versionName 和 version.json 的 tag 逐字相同 (`verifyVersion`), 只验"是不是 zip"不够.
  **坑**: jsDelivr 按文件各自缓存, `@release` 又是分支引用 (分支缓存 12 小时), 真出现过 18 字节的
  version.json 已经刷新成新版、2MB 的 apk 还停在上一版 —— 客户端"检测到新版本 → 下回来一个旧包 →
  装完 versionCode 没变", 用户看到的就是"apk 有但升级失败" (v1.11.0→v1.11.2 实打实踩到).
  版本对不上就抛异常换下一个源. 另外 CI 里 purge jsDelivr 要先 sleep 再打: 刚 push 完 GitHub raw
  未必同步好, 这时 purge 触发回源拿到的还是旧内容, 等于把旧版又缓存一轮
- 安装不预查 `canRequestPackageInstalls`, 下完直接拉系统安装器, 没授权由它自己弹提示 (同 bv). 授权本身绕不过去
  (Android 8+ 装 apk 的应用必须被允许"安装未知应用"); 询问框的"用其他应用安装"把包存进 Download 并交给
  别的应用 (选择器里排除系统安装器 —— 经选择器拉起它, 来源仍记在本应用), 借文件管理器的授权来装
- OTA 覆盖安装要求签名一致: 电视上必须装 CI 签名的包, 本地 debug 包装不上去

## 电视版与平板版

两个 product flavor (`tv` / `pad`), 同一份代码、同一个包名和签名. 差别:
- 清单: 界面 (activity) 注册在 `src/tv` / `src/pad` 的 AndroidManifest 里, main 里只有权限和 provider.
  电视注册 MainActivity + ComicActivity + NovelActivity (leanback); 平板注册 MainActivity + ReaderActivity
- 代码里用 `BuildConfig.PAD` 分支 (编译期常量, R8 会把另一版的分支和用不到的界面整个删掉)
- 平板只有一个阅读界面 `ReaderActivity`: 竖屏一屏一页, 不分漫画/小说两种模式, 每页自己决定怎么显示 ——
  纯图片页解码成位图放 `ZoomImageView` (双指缩放), 文字页走 WebView + 章内分页, 原生显示不了的图
  (动图/高宽比 > 3 的条漫) 走 WebView 铺满屏宽上下滚. 翻页: 点左右三成宽 / 左右滑 / 音量键 (菜单里可关); 点中间出菜单.
  触摸全由最上层的 touchLayer 接住统一判, WebView 收不到触摸
- 主题/分页脚本/字号档位在 `NovelStyle`, 两版共用 (NovelActivity 也用它, 改了两边都生效)
- 平板转屏不重建界面 (configChanges), 首页按屏宽重算列数, 阅读界面重排文字页并按章内比例回到原位置
- 平板首页: 添加数据源时本地目录排第一; 没有菜单键, 帮助做成工具区的一个格子, 长按书 = 移出最近阅读/删索引
- OTA: 两版各取各的包 (`BuildConfig.APK_NAME` = malguem-tv.apk / malguem-pad.apk), version.json 共用一份.
  平板版不发布, 默认源上没有 malguem-pad.apk, 平板上的检查更新只有配了自定义更新源 (自己放的目录) 才有用

## 架构速记

- 数据源: `ResourceInterface` 四个实现 (webdav/smb/local/opds), 配置序列化成 json 存 SQLite (`Database.java`), 按字节区间 `Slice` 随机读;
  OPDS 目录按标题映射进 pwd 模型, Range 读复用 WebdavResource 的 http 客户端
- 只支持 epub 与 cbz (都是 zip 壳, 共用 `LazyZip` 的流式随机读, `Books` 按后缀分派并给出 isBook/stripExt);
  pdf 支持做过又拆掉了, 别再加回来 (PdfRenderer 只认本地文件, 整本下载与产品定位不符); cbr 是 rar 壳没法流式读, 同理别加
- `LazyZip`: 只按 HTTP Range 拉需要的 zip 条目 (EOCD → 中央目录 → 按需取本地头+数据), 一批条目合成一次 multi-range 请求;
  `LazyEpub` 在其上按 opf 解释包内容, `LazyCbz` 把图片按文件名自然序当页 (page2 在 page10 前), 每页一张图, 用 `cbz-page/页码.ext` 引用避开文件名编码问题
- cbz 只有漫画模式 (没有文字流), 切小说模式的入口在 ComicActivity 菜单与 MainActivity 长按菜单里都禁掉了
- 两种格式的索引共用 epub_index 表: epub 索引是 `{"v":2,...}`, cbz 是 `{"v":1,"kind":"cbz",...}`, 靠 kind 区分
- zip 偏移量全程用 long (`Slice.offset` 是 Long), `LazyZip` 认 Zip64 (EOCD 定位器 → Zip64 EOCD 记录 → 条目的 0x0001 扩展字段),
  2GB 以上的包和 65535 条目以上的包都能读. 单个条目仍受 byte[] 限制 (2GB), 漫画图片碰不到.
  **坑**: Python zipfile 过 2GB 就写 Zip64 记录但 EOCD 里填的还是真值, 所以"字段是不是 F"不能当有没有 Zip64 的判据, 看定位器在不在
- WebDAV 的路径一律用 `HttpUrl.addPathSegment` 逐段编码 (`resolve`), 别拼字符串: 文件名里的 `#` `?` `%` 会被当成 URL 语法.
  PROPFIND 响应用 `XmlPullParser` 按本地名解析, 不认前缀 (Nextcloud 是 `d:`, Apache/alist 是 `D:`), 目录以 `<collection/>` 为准
- `WebdavResource` 处理 multipart range 响应; 注意服务器可能合并相邻 range (RFC 7233),
  分段必须按覆盖关系分配 (`assignParts`), 不能按 offset 精确配对
- OPDS 漫画不走整本随机读, 走服务端页流 (OPDS-PSE): feed 的 entry 里给了 `pse:count` 和带 {pageNumber}
  的模板链接时, `Books.open` 返回 `OpdsBook` (完全不经 LazyZip), 按页号取单张图; 封面用 feed 里的
  thumbnail (几 KB, 不必为列表上一张小图开整本). 这类书不需要索引, IndexCrawler 用 `Books.streamed` 跳过,
  不然"重建索引"会为每本拉一次整本.
  **坑**: Komga 的下载端点压根不认 Range —— 实测带 Range 的请求照样回 200 + 完整文件 (单段/multi-range 都试过),
  LazyZip 的按需读在它上面退化成"每读一小段拉一次整本" (一本 62MB 的全彩漫画, 翻每页都是 62MB, 走 PSE 后单页 39KB).
  PSE 页号按规范是 0..N-1, **别写成 index+1**: Komga 上首页会错位成第二页, 翻到末页直接 400.
  文字 epub 服务端不给 PSE link (硬打 pages 端点返回 500), 所以小说模式照走 LazyEpub —— NovelActivity
  专门用 `Books.openText`, 不能让页流顶替文字流 (那边给的是图片, 字号/夜间/重排全废)
- 本地数据源只能用 `DirPicker` 选目录 (存储卷列表 → 逐级进目录), 不给手敲路径的入口: 遥控器打字太痛苦
- 局域网扫描 (`LanScanDialog`) 挂在 WebDAV/SMB/OPDS 三个添加弹窗的"扫描局域网"按钮上, 不是全局设置:
  填一个端口 → 扫本机 /24 网段 254 个 IP → 选中的 IP 回填进地址框 (webdav 默认 5244 补 /dav,
  opds 默认 25600 并按端口补 Komga/Kavita/Calibre-Web 的目录路径, smb 只回填 IP).
  做成配置项被否过一次: 扫描是"不知道服务器 IP"时的一次性辅助, 不是要长期维护的设置
- 阅读界面: `NovelActivity` (WebView 翻章) / `ComicActivity` (左右双栏), 文件列表菜单键/长按OK切换两种模式;
  两个 Activity 用 `Theme.Malguem.Reader` (windowFullscreen) + `Fullscreen.apply` 藏掉系统栏,
  阅读菜单关掉会让窗口重新获焦, 所以 onWindowFocusChanged 里要再藏一次
- 漫画页有两条显示路径, `ComicActivity.Pane` 每栏各管一套: 纯图片的页 (cbz / OPDS 页流, `Book.pageImage` 返回字节)
  解码成位图画在 `PageImageView` 上, 不经 WebView; html 页 (epub) 走 WebView. WebView 按需创建, 整本都是图片的书全程不建.
  `PageImageView.decode` 返回 null 的图自动退回 WebView: 动图 gif, 系统解不了的格式 (avif 要 Android 12),
  适应宽度下边长仍超 4096 的条漫 (超过 GPU 纹理尺寸, 硬件加速画出来是空白, 要分块才行, 还没做).
  翻页遮罩只在有栏走 WebView 时才盖 (位图是同一帧换上的, 不需要).
  epub 的页只在"正文没有文字且恰好一张包内图片"时算纯图片页 (`LazyEpub.pageImage`), 其余照旧走 WebView, 同一本书里可以混着来.
  预取线程会把下一屏提前解码好 (`predecoded`), 往前翻直接换位图; 往回翻和跳页是现解
- 两个阅读界面的 WebView 都用 `file:///android_asset/` 当 baseUrl (工程里根本没有 assets 目录, 纯历史占位),
  于是页面里的相对引用解析出来的 path 会带上这一段, `shouldInterceptRequest` 收到的是
  `/android_asset/cbz-page/0.jpg` —— 资源请求一律先过 `Books.webPath` 把它剥掉.
  **坑**: epub 长期没事只是走运, 它内部惯用 `../images/x.jpg`, 那个 `..` 恰好把 android_asset 抵消了;
  不带 `..` 的引用 (cbz 每一页、OPDS 页流每一页、和图片同级的 xhtml) 会整本白屏.
  v1.11.0 的 OPDS 页流就栽在这: 页码正常 (总页数来自 pse:count), 图一张都出不来
- 阅读中 OK/菜单键呼出阅读菜单: 目录跳转(`LazyEpub` 解析 ncx/nav, 存进 epub_index, 索引版本 v2) /
  SeekBar 跳页 / 小说字号+夜间(SharedPreferences 全局) / 漫画阅读方向rtl+单页(epub 表按书存) / 互切模式(顶替 Activity)
- 小说章内翻页靠 CSS 多列 + transform 平移 (`PAGER_INIT`/`PAGER_GO`): body 设 columnWidth + height:100vh
  排成多列, 翻页把 body 整体 translateX 一个 step (不用 scrollLeft —— 根元素 overflow:hidden 后有的 WebView 无视它).
  **坑**: 只有根元素能设 overflow:hidden, **body 绝不能设** —— 第二列往后全在 body 的溢出区里,
  一旦 hidden 就被裁掉, 而翻页移进视口的正是这些列, 表现为第一页正常、往后每页全白 (v1.10.0~v1.11.1 都有).
  这类纯 CSS/JS 的毛病别靠推理, 拿 Chrome DevTools 跑一遍就能复现 (WebView 同是 Blink 内核)
- 小说章内进度 page_offset 存万分比而非像素 (字号/夜间重排后按比例恢复); MainActivity 用 onResume 刷新列表
- 首页最前排是"最近阅读" (`epub.last_read` 倒序, `RecentEpub` 类型条目自带 namespace, 点开直接续读)
- release 开了 R8: Gson 反射模型(epub/cbz 索引、漫画布局)和 jcifs 的 keep 规则在 proguard-rules.pro.
  **坑**: `-keepclassmembers` 防不住 full mode 的 field value propagation —— 字段只被读、从不被写(写入全靠 Gson 反射)时,
  R8 判定它恒为 null 并把字段整个删掉, 编译期零警告. OTA 的 version.json 模型就这么被吃掉, release 包里 tag 永远是 null,
  所有更新源都报"内容不对", 而 debug 包一切正常 (只有 release 才跑 R8, 所以本地怎么测都没事).
  在 v1.8.0 的 CI 包上实测确认: dex 里压根没有 tag 字段; 这个模型从 OTA 落地起就没变过, 早期版本大概率同病.
  已改成 `org.json` 手解. 新增纯反序列化模型: 要么 `-keep class X { <fields>; }`, 要么手解, 且必须用 release 包实测
