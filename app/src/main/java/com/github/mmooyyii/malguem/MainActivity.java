package com.github.mmooyyii.malguem;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.widget.EditText;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.File;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Locale;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;


public class MainActivity extends AppCompatActivity {

    private FileListAdapter fileListAdapter;

    ResourceInterface client;
    int current_resource_id;
    List<String> pwd;
    boolean at_root_list = false;
    long kill_app_countdown = 0;
    private boolean skipFirstResume = true;
    private String versionName = "";
    private AppUpdater updater;
    // 目录拉取共用一个后台线程, 避免每次 FetchFileListTask 新建一个从不 shutdown 的 executor 泄漏线程
    private final ExecutorService fetchExecutor = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        setup_file_list();
        pwd = new ArrayList<>();
        show_version();
        updater = new AppUpdater(this);
        // 后台建索引时把进度并进右上角版本号那行小字
        IndexCrawler.setListener((built, running) -> runOnUiThread(() -> {
            if (isDestroyed()) {
                return;
            }
            android.widget.TextView v = findViewById(R.id.versionText);
            v.setText(running ? versionName + "  ·  " + getString(R.string.indexing, built) : versionName);
        }));
        // 索引重建只由首页"重建索引"按钮触发, 不做开机自动爬取 (网盘后端带宽宝贵, 主人偏好显式操作)
    }

    @Override
    protected void onDestroy() {
        IndexCrawler.setListener(null);
        fetchExecutor.shutdownNow();
        super.onDestroy();
    }

    public void setup_file_list() {
        RecyclerView fileListView = findViewById(R.id.fileListView);
        fileListAdapter = new FileListAdapter(this);
        var layoutManager = new GridLayoutManager(this, spanCount());
        // 分区标题占满一整行
        layoutManager.setSpanSizeLookup(new GridLayoutManager.SpanSizeLookup() {
            @Override
            public int getSpanSize(int position) {
                return fileListAdapter.getItem(position).type == ListItem.FileType.Header ? layoutManager.getSpanCount() : 1;
            }
        });
        fileListView.setLayoutManager(layoutManager);
        fileListView.setItemAnimator(null);
        fileListView.setHasFixedSize(true);
        fileListView.setAdapter(fileListAdapter);
        fileListAdapter.setOnItemAction(new FileListAdapter.OnItemAction() {
            @Override
            public void onClick(ListItem item) {
                onFileClicked(item);
            }

            @Override
            public boolean onLongClick(ListItem item) {
                return menuOnItem(item);
            }
        });
        init_resource_list();
    }

    // 一行几本: 电视固定 5 本; 平板按屏宽算 (竖屏 3~4 本, 横屏 6~7 本), 转屏时重算
    private int spanCount() {
        if (!BuildConfig.PAD) {
            return 5;
        }
        var c = getResources().getConfiguration();
        return Math.max(3, c.screenWidthDp / 150);
    }

    // 平板转屏不重建界面 (清单里的 configChanges), 正在浏览的目录不丢, 只把列数换掉
    @Override
    public void onConfigurationChanged(@androidx.annotation.NonNull android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        RecyclerView list = findViewById(R.id.fileListView);
        if (list.getLayoutManager() instanceof GridLayoutManager) {
            ((GridLayoutManager) list.getLayoutManager()).setSpanCount(spanCount());
        }
    }

    // 开书: 平板只有一个阅读界面; 电视按书的模式分漫画/小说 (cbz 恒定走漫画, 库里的 view_type 可能是从别处切过来的旧值)
    private void openBook(int resourceId, String uri, String clientJson, ListItem.ViewType viewType) {
        Class<?> target;
        if (BuildConfig.PAD) {
            target = ReaderActivity.class;
        } else if (viewType == ListItem.ViewType.Comic || Books.isCbz(uri)) {
            target = ComicActivity.class;
        } else {
            target = NovelActivity.class;
        }
        var intent = new Intent(MainActivity.this, target);
        intent.putExtra("resource_id", resourceId);
        intent.putExtra("book_uri", uri);
        intent.putExtra("client", clientJson);
        startActivity(intent);
    }

    private void onFileClicked(ListItem file) {
        switch (file.type) {
            case AddWebDav: {
                showAddChooser();
                break;
            }
            case Help: {
                showHelpDialog();
                break;
            }
            case CheckUpdate: {
                updater.checkManually();
                break;
            }
            case RebuildIndex: {
                Toast.makeText(this, R.string.rebuild_started, Toast.LENGTH_SHORT).show();
                IndexCrawler.start(this);
                break;
            }
            case Resource: {
                var db = Database.getInstance(this).getDatabase();
                client = db.get_resource(file.id);
                current_resource_id = file.id;
                if (client == null) {
                    android.widget.Toast.makeText(MainActivity.this, R.string.db_error, Toast.LENGTH_SHORT).show();
                } else {
                    new FetchFileListTask().executeTask();
                }
                break;
            }
            case Dir: {
                pwd.add(file.name);
                new FetchFileListTask().executeTask();
                break;
            }
            case Epub: {
                var db = Database.getInstance(this).getDatabase();
                var info = db.get_epub_info(file.id, make_uri(file.name));
                openBook(file.id, make_uri(file.name), client.to_json(), info.view_type);
                break;
            }
            case RecentEpub: {
                // 首页"最近阅读"直接开书, 数据源配置从库里取, 不经过目录浏览
                var db = Database.getInstance(this).getDatabase();
                var c = db.get_resource(file.id);
                if (c == null) {
                    Toast.makeText(MainActivity.this, R.string.source_gone, Toast.LENGTH_SHORT).show();
                    break;
                }
                openBook(file.id, file.uri, c.to_json(), file.view_type);
                break;
            }
        }
    }

    private void showDeleteConfirmationDialog(int id) {
        // 创建 AlertDialog.Builder 对象
        AlertDialog.Builder builder = new AlertDialog.Builder(this);

        // 设置对话框标题
        builder.setTitle(R.string.confirm_delete);

        // 设置确认按钮及其点击事件
        builder.setPositiveButton(R.string.delete, (dialog, which) -> {
            // 处理删除操作，这里简单地显示一个 Toast 消息
            var db = Database.getInstance(MainActivity.this).getDatabase();
            db.delete_resource(id);
            Toast.makeText(MainActivity.this, R.string.delete_ok, Toast.LENGTH_SHORT).show();
            dialog.dismiss(); // 关闭对话框
            init_resource_list();
        });
        // 设置取消按钮及其点击事件
        builder.setNegativeButton(R.string.cancel, (dialog, which) -> {
            // 取消操作，关闭对话框
            dialog.dismiss();
        });

        // 创建并显示对话框
        AlertDialog dialog = builder.create();
        dialog.show();
    }

    // 新增数据源: 先选类型, 再进对应配置弹窗 (不知道服务器 IP 就用弹窗里的"扫描局域网")
    // 平板以本地目录为主, 排在第一个
    private void showAddChooser() {
        String[] types = {"WebDAV", "SMB", getString(R.string.source_opds), getString(R.string.source_local)};
        if (BuildConfig.PAD) {
            types = new String[]{getString(R.string.source_local), "WebDAV", "SMB", getString(R.string.source_opds)};
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.choose_source_type)
                .setItems(types, (dialog, item) -> {
                    int which = BuildConfig.PAD ? (item + 3) % 4 : item;
                    if (which == 0) {
                        showWebdavDialog(null, null, null, null);
                    } else if (which == 1) {
                        showSmbDialog(null, null, null, null, null, null);
                    } else if (which == 2) {
                        showOpdsDialog(null, null, null, null);
                    } else {
                        showLocalDialog(null, null);
                    }
                })
                .show();
    }

    // OPDS 书库: 复用 URL/用户名/密码 弹窗; Kavita 这类 key 拼在 URL 里的, 用户名密码留空即可
    private void showOpdsDialog(String url, String user, String pass, Integer editId) {
        View dialogView = getLayoutInflater().inflate(R.layout.dialog_login, null);
        final EditText etUsername = dialogView.findViewById(R.id.et_username);
        final EditText etPassword = dialogView.findViewById(R.id.et_password);
        final EditText etUrl = dialogView.findViewById(R.id.et_url);
        if (url != null) {
            etUrl.setText(url);
        }
        if (user != null) {
            etUsername.setText(user);
        }
        if (pass != null) {
            etPassword.setText(pass);
        }
        // 默认端口按 Komga 给, 扫到后按端口补上各家的 opds 路径
        dialogView.findViewById(R.id.btn_scan).setOnClickListener(v ->
                LanScanDialog.show(this, 25600, (ip, port) ->
                        etUrl.setText("http://" + ip + ":" + port + opdsPath(port))));
        new AlertDialog.Builder(this)
                .setTitle(editId == null ? R.string.add_opds : R.string.edit_opds)
                .setView(dialogView)
                .setPositiveButton(getString(editId == null ? R.string.ok_add : R.string.ok_save), (dialog, which) -> {
                    String username = etUsername.getText().toString();
                    String password = etPassword.getText().toString();
                    String u = etUrl.getText().toString().trim();
                    var r = new OpdsResource(u, username, password);
                    var db = Database.getInstance(MainActivity.this).getDatabase();
                    if (editId == null) {
                        db.add_resource(u, 4, r.to_json());
                    } else {
                        db.update_resource(editId, u, 4, r.to_json());
                    }
                    Toast.makeText(MainActivity.this, editId == null ? R.string.add_ok : R.string.edit_saved_warn, Toast.LENGTH_LONG).show();
                    init_resource_list();
                })
                .setNegativeButton(R.string.cancel, (dialog, which) -> dialog.dismiss())
                .show();
    }

    // 各家 OPDS 的目录路径, 扫到端口后顺手补上, 省得主人在电视上敲一长串
    private static String opdsPath(int port) {
        switch (port) {
            case 25600:
                return "/opds/v1.2/catalog"; // Komga
            case 5000:
                return "/api/opds"; // Kavita (还要接自己的 api key)
            case 8083:
                return "/opds"; // Calibre-Web
            default:
                return "";
        }
    }

    // editId 为 null 是新增, 否则是编辑该 id 的数据源 (update 保 id, 进度不丢)
    private void showWebdavDialog(String url, String user, String pass, Integer editId) {
        View dialogView = getLayoutInflater().inflate(R.layout.dialog_login, null);
        final EditText etUsername = dialogView.findViewById(R.id.et_username);
        final EditText etPassword = dialogView.findViewById(R.id.et_password);
        final EditText etUrl = dialogView.findViewById(R.id.et_url);
        if (url != null) {
            etUrl.setText(url);
        }
        if (user != null) {
            etUsername.setText(user);
        }
        if (pass != null) {
            etPassword.setText(pass);
        }
        // 默认端口按 alist 给, 扫到 5244 就顺手补上它的 /dav
        dialogView.findViewById(R.id.btn_scan).setOnClickListener(v ->
                LanScanDialog.show(this, 5244, (ip, port) ->
                        etUrl.setText("http://" + ip + ":" + port + (port == 5244 ? "/dav" : "/"))));
        new AlertDialog.Builder(this)
                .setTitle(editId == null ? R.string.add_webdav : R.string.edit_webdav)
                .setView(dialogView)
                .setPositiveButton(getString(editId == null ? R.string.ok_add : R.string.ok_save), (dialog, which) -> {
                    String username = etUsername.getText().toString();
                    String password = etPassword.getText().toString();
                    String u = etUrl.getText().toString();
                    var r = new WebdavResource(u, username, password);
                    var db = Database.getInstance(MainActivity.this).getDatabase();
                    if (editId == null) {
                        db.add_resource(u, 1, r.to_json());
                    } else {
                        db.update_resource(editId, u, 1, r.to_json());
                    }
                    Toast.makeText(MainActivity.this, editId == null ? R.string.add_ok : R.string.edit_saved_warn, Toast.LENGTH_LONG).show();
                    init_resource_list();
                })
                .setNegativeButton(R.string.cancel, (dialog, which) -> dialog.dismiss())
                .show();
    }

    private void showSmbDialog(String host, String share, String user, String pass, String domain, Integer editId) {
        View dialogView = getLayoutInflater().inflate(R.layout.dialog_smb, null);
        final EditText etHost = dialogView.findViewById(R.id.et_host);
        final EditText etShare = dialogView.findViewById(R.id.et_share);
        final EditText etUsername = dialogView.findViewById(R.id.et_username);
        final EditText etPassword = dialogView.findViewById(R.id.et_password);
        if (host != null) {
            etHost.setText(host);
        }
        if (share != null) {
            etShare.setText(share);
        }
        if (user != null) {
            etUsername.setText(user);
        }
        if (pass != null) {
            etPassword.setText(pass);
        }
        // SMB 端口固定 445, 扫到的只回填 IP (jcifs 连的是默认端口)
        dialogView.findViewById(R.id.btn_scan).setOnClickListener(v ->
                LanScanDialog.show(this, 445, (ip, port) -> etHost.setText(ip)));
        // 弹窗里不放 domain 输入, 编辑时原样保留
        final String keepDomain = domain == null ? "" : domain;
        new AlertDialog.Builder(this)
                .setTitle(editId == null ? R.string.add_smb : R.string.edit_smb)
                .setView(dialogView)
                .setPositiveButton(getString(editId == null ? R.string.ok_add : R.string.ok_save), (dialog, which) -> {
                    String h = etHost.getText().toString().trim();
                    String s = etShare.getText().toString().trim();
                    String u = etUsername.getText().toString();
                    String p = etPassword.getText().toString();
                    var r = new SmbResource(h, s, u, p, keepDomain);
                    var db = Database.getInstance(MainActivity.this).getDatabase();
                    if (editId == null) {
                        db.add_resource("smb://" + h + "/" + s, 2, r.to_json());
                    } else {
                        db.update_resource(editId, "smb://" + h + "/" + s, 2, r.to_json());
                    }
                    Toast.makeText(MainActivity.this, editId == null ? R.string.add_ok : R.string.edit_saved_warn, Toast.LENGTH_LONG).show();
                    init_resource_list();
                })
                .setNegativeButton(R.string.cancel, (dialog, which) -> dialog.dismiss())
                .show();
    }

    // 本地目录只能选不能敲: 电视上输路径太痛苦, 走 DirPicker 一级级点进去
    private void showLocalDialog(String path, Integer editId) {
        // 没权限时目录一片空白, 先把主人送去授权页, 回来再点一次添加
        if (!ensureStoragePermission()) {
            Toast.makeText(this, R.string.need_storage_permission, Toast.LENGTH_LONG).show();
            return;
        }
        DirPicker.show(this, path, p -> {
            var r = new LocalResource(p);
            var db = Database.getInstance(MainActivity.this).getDatabase();
            if (editId == null) {
                db.add_resource(p, 3, r.to_json());
            } else {
                db.update_resource(editId, p, 3, r.to_json());
            }
            Toast.makeText(MainActivity.this, editId == null ? R.string.add_ok : R.string.edit_saved_warn, Toast.LENGTH_LONG).show();
            init_resource_list();
        });
    }

    // 本地硬盘读取需要存储权限: R+ 走"所有文件访问", 以下走运行时 READ_EXTERNAL_STORAGE.
    // 返回是否已经拿到权限, 没拿到就顺手拉起授权界面
    private boolean ensureStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()) {
                return true;
            }
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
            return false;
        }
        if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED) {
            return true;
        }
        requestPermissions(new String[]{android.Manifest.permission.READ_EXTERNAL_STORAGE}, 1);
        return false;
    }


    // 主界面右上角小字显示版本号 (CI 构建时 versionName = tag 名, 本地是 dev); 后台建索引时也借这行显示进度
    private void show_version() {
        try {
            versionName = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            versionName = "";
        }
        android.widget.TextView v = findViewById(R.id.versionText);
        v.setText(versionName);
    }

    public void init_resource_list() {
        at_root_list = true;
        var db = Database.getInstance(this).getDatabase();
        var recents = db.recent_books(5);
        var sources = db.resource_list();
        // 分区展示: 最近阅读(有才显示) / 数据源+功能格子
        var list = new ArrayList<ListItem>();
        if (!recents.isEmpty()) {
            list.add(new ListItem(0, getString(R.string.section_recent), ListItem.FileType.Header));
            list.addAll(recents);
        }
        list.add(new ListItem(0, getString(R.string.section_sources), ListItem.FileType.Header));
        list.addAll(sources);
        list.add(new ListItem(0, getString(R.string.add_source), ListItem.FileType.AddWebDav));
        // 功能格子单独一个"工具"区, 不和数据源混排
        list.add(new ListItem(0, getString(R.string.section_tools), ListItem.FileType.Header));
        list.add(new ListItem(0, getString(R.string.check_update), ListItem.FileType.CheckUpdate));
        list.add(new ListItem(0, getString(R.string.rebuild_index), ListItem.FileType.RebuildIndex));
        if (BuildConfig.PAD) {
            // 平板没有菜单键, 帮助 (缓存/清缓存) 放成一个格子
            list.add(new ListItem(0, getString(R.string.help_title), ListItem.FileType.Help));
        }
        fileListAdapter.setClient(null);
        fileListAdapter.setItems(list);
        findViewById(R.id.listLoading).setVisibility(View.GONE);
        findViewById(R.id.emptyHint).setVisibility(
                recents.isEmpty() && sources.isEmpty() ? View.VISIBLE : View.GONE);
        ensureListFocus();
    }

    // 待机黑屏回来会走 onResume 重刷列表, notifyDataSetChanged 把聚焦的条目连同焦点一起冲掉;
    // 而窗口焦点自始至终没变过, 系统不会再补一次默认焦点 —— 整屏没有 focus, 方向键谁都不接,
    // 遥控器看着像失灵. 列表刷新后主动把焦点接回列表 (onKeyDown 里还有一道兜底)
    private void ensureListFocus() {
        RecyclerView list = findViewById(R.id.fileListView);
        list.post(() -> {
            if (!hasWindowFocus() || list.hasFocus()) {
                return; // 焦点在弹窗上或本来就在列表里, 别抢
            }
            if (focusLost()) {
                list.requestFocus();
            }
        });
    }

    // 添加/编辑数据源这类对话框关掉时, 窗口焦点比 init_resource_list 里那次 post 回来得晚:
    // ensureListFocus 撞上 hasWindowFocus()==false 就放弃了, 可列表焦点已被 notifyDataSetChanged 冲掉,
    // 系统又不认为窗口焦点变过, 不补默认焦点 —— 整屏没有 focus, 方向键全不认.
    // 窗口焦点真正回来时再补一次, 不必等用户先按一下键去触发 onKeyDown 的兜底
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            ensureListFocus();
        }
    }

    // 当前没有任何有效焦点: 没人持有, 或持有者是 DecorView / 已经从窗口上摘掉的旧条目
    private boolean focusLost() {
        var f = getCurrentFocus();
        return f == null || f == getWindow().getDecorView() || !f.isAttachedToWindow();
    }

    private static boolean isDpadKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                || keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                || keyCode == KeyEvent.KEYCODE_DPAD_CENTER;
    }

    // 从阅读界面回来时刷新列表 (进度徽标/最近阅读). 用 onResume 而不是 ActivityResult:
    // 阅读中切换模式会 finish 旧 reader 再起新 reader, result 链会断, onResume 能覆盖所有返回路径
    @Override
    protected void onResume() {
        super.onResume();
        if (skipFirstResume) {
            skipFirstResume = false; // onCreate 里 init_resource_list 已经初始化过
            return;
        }
        if (at_root_list) {
            init_resource_list();
        } else {
            new FetchFileListTask().executeTask();
        }
    }


    // menu 键(或长按OK): 书切换小说/漫画, 数据源编辑/删除, 最近阅读切换/移除; 没聚焦可操作项时显示帮助;
    // config/设置键 = 对聚焦的书删索引
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // 走到 Activity 说明没有 view 消费这个键: 方向键落到这里就是整屏丢了焦点, 先把焦点接回列表
        if (focusLost() && isDpadKey(keyCode)) {
            RecyclerView list = findViewById(R.id.fileListView);
            if (list.requestFocus()) {
                return true;
            }
        }
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            if (!menuOnFocusedItem()) {
                showHelpDialog();
            }
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_SETTINGS) {
            showBookConfigDialog();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // 取 RecyclerView 当前聚焦的条目, 没有则返回 null
    private ListItem focusedItem() {
        RecyclerView list = findViewById(R.id.fileListView);
        var focused = list.getFocusedChild();
        if (focused == null) {
            return null;
        }
        var holder = list.findContainingViewHolder(focused);
        if (holder == null) {
            return null;
        }
        int pos = holder.getAdapterPosition();
        if (pos < 0) {
            return null;
        }
        return fileListAdapter.getItem(pos);
    }

    private boolean menuOnFocusedItem() {
        var item = focusedItem();
        return item != null && menuOnItem(item);
    }

    // 菜单键与长按 OK 共用: 数据源=编辑/删除, 书=切换阅读模式, 最近阅读=切换/移除
    private boolean menuOnItem(ListItem item) {
        if (item.type == ListItem.FileType.Resource) {
            showResourceMenu(item);
            return true;
        }
        if (BuildConfig.PAD && (item.type == ListItem.FileType.Epub || item.type == ListItem.FileType.RecentEpub)) {
            showPadBookMenu(item);
            return true;
        }
        if (item.type == ListItem.FileType.Epub) {
            // cbz 只有图片, 切小说模式没有意义
            if (Books.isCbz(item.name)) {
                Toast.makeText(this, R.string.comic_only, Toast.LENGTH_SHORT).show();
                return true;
            }
            var db = Database.getInstance(this).getDatabase();
            db.switch_view_type(item.id, item.uri != null ? item.uri : make_uri(item.name));
            new FetchFileListTask().executeTask();
            return true;
        }
        if (item.type == ListItem.FileType.RecentEpub) {
            showRecentMenu(item);
            return true;
        }
        if (item.type == ListItem.FileType.CheckUpdate) {
            showUpdateSourceDialog();
            return true;
        }
        return false;
    }

    // 自定义更新源: 大陆无代理时 github 与镜像全灭, 指到家里 alist 之类的内网 http 目录最稳.
    // 目录下需有 malguem-tv.apk 与 version.json, 支持 http://user:pass@host/path/ 内联凭据
    private void showUpdateSourceDialog() {
        View dialogView = getLayoutInflater().inflate(R.layout.dialog_update_source, null);
        final EditText etUrl = dialogView.findViewById(R.id.et_url);
        var prefs = getSharedPreferences("settings", MODE_PRIVATE);
        etUrl.setText(prefs.getString("update_source", ""));
        new AlertDialog.Builder(this)
                .setTitle(R.string.update_source_title)
                .setView(dialogView)
                .setPositiveButton(R.string.ok_save, (dialog, which) -> {
                    prefs.edit().putString("update_source", etUrl.getText().toString().trim()).apply();
                    Toast.makeText(this, R.string.save_ok, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.cancel, (dialog, which) -> dialog.dismiss())
                .show();
    }

    private void showResourceMenu(ListItem item) {
        new AlertDialog.Builder(this)
                .setTitle(item.name)
                .setItems(new String[]{getString(R.string.edit), getString(R.string.delete)}, (dialog, which) -> {
                    if (which == 0) {
                        editResource(item.id);
                    } else {
                        showDeleteConfirmationDialog(item.id);
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // 编辑数据源: 预填现有配置, 保存时保住 id, 各书的阅读进度不丢
    private void editResource(int id) {
        var db = Database.getInstance(this).getDatabase();
        var r = db.get_resource(id);
        if (r == null) {
            Toast.makeText(this, R.string.db_error, Toast.LENGTH_SHORT).show();
            return;
        }
        if (r instanceof OpdsResource) {
            var o = (OpdsResource) r;
            showOpdsDialog(o.url, o.username, o.password, id);
        } else if (r instanceof WebdavResource) {
            var w = (WebdavResource) r;
            showWebdavDialog(w.url, w.username, w.password, id);
        } else if (r instanceof SmbResource) {
            var s = (SmbResource) r;
            showSmbDialog(s.host, s.share, s.username, s.password, s.domain, id);
        } else if (r instanceof LocalResource) {
            showLocalDialog(((LocalResource) r).root, id);
        }
    }

    // 平板长按书: 只有一个阅读界面, 没有漫画/小说可切; 也没有设置键, 删索引放进这里
    private void showPadBookMenu(ListItem item) {
        boolean recent = item.type == ListItem.FileType.RecentEpub;
        var labels = new ArrayList<String>();
        if (recent) {
            labels.add(getString(R.string.menu_remove_recent));
        }
        labels.add(getString(R.string.book_delete_index));
        new AlertDialog.Builder(this)
                .setTitle(Books.stripExt(item.name))
                .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                    var db = Database.getInstance(this).getDatabase();
                    if (recent && which == 0) {
                        db.clear_last_read(item.id, item.uri);
                        init_resource_list();
                        return;
                    }
                    String ns = recent ? item.ns : client.to_json();
                    String uri = item.uri != null ? item.uri : make_uri(item.name);
                    db.delete_epub_index(ns, uri);
                    CoverLoader.get(this).removeCover(ns, uri);
                    Toast.makeText(this, R.string.deleted, Toast.LENGTH_SHORT).show();
                    if (at_root_list) {
                        init_resource_list();
                    } else {
                        new FetchFileListTask().executeTask();
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void showRecentMenu(ListItem item) {
        new AlertDialog.Builder(this)
                .setTitle(item.name)
                .setItems(new String[]{getString(R.string.menu_switch_view), getString(R.string.menu_remove_recent)}, (dialog, which) -> {
                    var db = Database.getInstance(this).getDatabase();
                    if (which == 0) {
                        if (Books.isCbz(item.uri)) {
                            Toast.makeText(this, R.string.comic_only, Toast.LENGTH_SHORT).show();
                            return;
                        }
                        db.switch_view_type(item.id, item.uri);
                    } else {
                        db.clear_last_read(item.id, item.uri);
                    }
                    init_resource_list();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // 帮助: 版本 + 按键说明 + 缓存概况 (covers 封面缩略图, updates OTA 包, SQLite 里的 epub 索引) + 检查更新
    private void showHelpDialog() {
        File covers = new File(getCacheDir(), "covers");
        File updates = new File(getCacheDir(), "updates");
        long coverBytes = dir_size(covers);
        long updateBytes = dir_size(updates);
        var db = Database.getInstance(this).getDatabase();
        long[] index = db.epub_index_stats();
        String version;
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            version = "?";
        }
        String msg = getString(R.string.help_version, version)
                + "\n\n" + getString(BuildConfig.PAD ? R.string.help_touch : R.string.help_keys)
                + "\n\n" + getString(R.string.help_cache,
                file_count(covers), format_size(coverBytes),
                index[0], format_size(index[1]),
                format_size(updateBytes));
        new AlertDialog.Builder(this)
                .setTitle(R.string.help_title)
                .setMessage(msg)
                .setPositiveButton(R.string.check_update, (dialog, which) -> updater.checkManually())
                .setNeutralButton(R.string.clear_cache, (dialog, which) -> {
                    CoverLoader.get(this).clearMemory();
                    delete_children(covers);
                    delete_children(updates);
                    db.clear_epub_index();
                    Toast.makeText(this, getString(R.string.cleared,
                            format_size(coverBytes + updateBytes + index[1])), Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.close, (dialog, which) -> dialog.dismiss())
                .show();
    }

    // config 键: 删除当前聚焦那本书的索引与封面缓存 (换源/文件被替换后手动重建用)
    private void showBookConfigDialog() {
        var item = focusedItem();
        if (item == null) {
            return;
        }
        final String ns;
        final String uri;
        if (item.type == ListItem.FileType.Epub && client != null) {
            ns = client.to_json();
            uri = item.uri != null ? item.uri : make_uri(item.name);
        } else if (item.type == ListItem.FileType.RecentEpub) {
            ns = item.ns;
            uri = item.uri;
        } else {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(item.name)
                .setItems(new String[]{getString(R.string.book_delete_index)}, (dialog, which) -> {
                    var db = Database.getInstance(this).getDatabase();
                    db.delete_epub_index(ns, uri);
                    CoverLoader.get(this).removeCover(ns, uri);
                    Toast.makeText(this, R.string.deleted, Toast.LENGTH_SHORT).show();
                    if (at_root_list) {
                        init_resource_list();
                    } else {
                        new FetchFileListTask().executeTask();
                    }
                })
                .setNegativeButton(R.string.cancel, (dialog, which) -> dialog.dismiss())
                .show();
    }

    private static File[] list_files(File dir) {
        File[] files = dir.listFiles();
        return files == null ? new File[0] : files;
    }

    private static long dir_size(File dir) {
        long total = 0;
        for (var f : list_files(dir)) {
            total += f.isDirectory() ? dir_size(f) : f.length();
        }
        return total;
    }

    private static int file_count(File dir) {
        int n = 0;
        for (var f : list_files(dir)) {
            n += f.isDirectory() ? file_count(f) : 1;
        }
        return n;
    }

    private static void delete_children(File dir) {
        for (var f : list_files(dir)) {
            if (f.isDirectory()) {
                delete_children(f);
            }
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private static String format_size(long bytes) {
        if (bytes >= 1 << 20) {
            return String.format(Locale.CHINA, "%.1f MB", bytes / 1048576.0);
        }
        if (bytes >= 1 << 10) {
            return String.format(Locale.CHINA, "%.1f KB", bytes / 1024.0);
        }
        return bytes + " B";
    }

    @Override
    public void onBackPressed() {
        if (at_root_list) {
            var now = Instant.now().toEpochMilli();
            if (now < kill_app_countdown) {
                android.os.Process.killProcess(android.os.Process.myPid());
                System.exit(0);
            } else {
                kill_app_countdown = now + 1000;
                android.widget.Toast.makeText(MainActivity.this, R.string.press_back_again, Toast.LENGTH_SHORT).show();
            }
        } else if (pwd.isEmpty()) {
            init_resource_list();
        } else {
            pwd.remove(pwd.size() - 1);
            new FetchFileListTask().executeTask();
        }
    }


    // 目录拉取失败时给出分类过的原因和重试入口, 不再只丢一个 toast 停在旧列表上
    private void showListError(Exception e) {
        if (isDestroyed()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.list_error_title)
                .setMessage(Errors.describe(this, e))
                .setPositiveButton(R.string.retry, (dialog, which) -> new FetchFileListTask().executeTask())
                .setNegativeButton(R.string.back_home, (dialog, which) -> {
                    pwd.clear();
                    init_resource_list();
                })
                .show();
    }

    private class FetchFileListTask {
        private final Handler handler = new Handler(Looper.getMainLooper());

        public void executeTask() {
            // 只会从主线程发起 (点击/按键/对话框回调), 直接操作 view
            findViewById(R.id.listLoading).setVisibility(View.VISIBLE);
            findViewById(R.id.emptyHint).setVisibility(View.GONE);
            fetchExecutor.execute(() -> {
                at_root_list = false;
                List<ListItem> fileList;
                try {
                    fileList = client.ls(current_resource_id, pwd);
                } catch (Exception e) {
                    // 这里在后台线程, UI 操作必须切回主线程
                    handler.post(() -> {
                        findViewById(R.id.listLoading).setVisibility(View.GONE);
                        showListError(e);
                    });
                    return;
                }
                var epubs = new ArrayList<String>();
                for (var file : fileList) {
                    if (file.type == ListItem.FileType.Epub) {
                        file.uri = make_uri(file.name);
                        epubs.add(file.uri);
                    }
                }
                var db = Database.getInstance(MainActivity.this).getDatabase();
                var map = db.get_view_types(current_resource_id, epubs);
                for (var file : fileList) {
                    if (file.type == ListItem.FileType.Epub && map.containsKey(file.uri)) {
                        var info = map.get(file.uri);
                        assert info != null;
                        file.view_type = info.view_type;
                        file.total_page = info.total_page;
                        file.read_to_page = info.read_to_page;
                    }
                }
                final var finalFileList = fileList;
                handler.post(() -> {
                    findViewById(R.id.listLoading).setVisibility(View.GONE);
                    fileListAdapter.setClient(client);
                    fileListAdapter.setPwd(pwd);
                    fileListAdapter.setItems(finalFileList);
                    ensureListFocus();
                });
            });
        }
    }

    private String make_uri(String filename) {
        StringBuilder cur = new StringBuilder();
        for (var p : pwd) {
            cur.append("/").append(p);
        }
        cur.append("/").append(filename);
        return cur.toString();
    }
}