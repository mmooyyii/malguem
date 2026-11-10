package com.github.mmooyyii.malguem;

import com.google.gson.Gson;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Credentials;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

public class WebdavResource implements ResourceInterface {
    String url;
    String username;
    String password;

    private final OkHttpClient client = new OkHttpClient();

    // 高延迟链路(如 Alist 代理网盘)上单连接吞吐有限, 大批量 range 拆成多条连接并行拉
    private static final int MAX_PARALLEL = 4;
    private static final long BYTES_PER_CONN = 512 * 1024; // 每多开一条连接所需的最小数据量
    private static final ExecutorService parallel_pool = Executors.newFixedThreadPool(MAX_PARALLEL);
    // 观测到服务器不支持 Range(返回 200 全量)后不再拆分, 避免并行请求各自拉全文件
    private volatile boolean range_unsupported = false;

    private final Pattern pattern_ranges = Pattern.compile("bytes (\\d+)-(\\d+)/");

    private static final byte[] ContentRanges = "Content-Range:".getBytes();


    WebdavResource(String url, String username, String passwd) {
        this.url = url == null ? "" : url;
        this.username = username;
        this.password = passwd;
    }

    public static String url_decode(String encoded) throws UnsupportedEncodingException {
        // 先将 %20 替换为一个临时占位符，这里用一个特殊字符，如 \u0000
        String temp = encoded.replace("+", "fuck java can't url decode correctly");
        // 使用标准的 URLDecoder 进行解码
        String decoded = URLDecoder.decode(temp, "UTF-8");
        // 再将占位符替换回空格
        return decoded.replace("fuck java can't url decode correctly", "+");
    }

    // 基地址 + 逐段编码的路径. 不能直接拼字符串: 文件名里的 # ? % 会被当成 URL 语法
    // ("第#01话.cbz" 的 # 之后整段被当 fragment 丢掉, 请求到的是另一个不存在的文件)
    private HttpUrl resolve(List<String> segments) throws IOException {
        var base = HttpUrl.parse(url);
        if (base == null) {
            throw new IOException("地址无效: " + url);
        }
        var b = base.newBuilder();
        for (var seg : segments) {
            if (!seg.isEmpty()) {
                b.addPathSegment(seg);
            }
        }
        return b.build();
    }

    // uri 是 "/目录/.../文件名" 形式的未编码路径; OPDS 借用本类时 url 为空, uri 就是服务端给的完整下载链接
    private HttpUrl resolve(String uri) throws IOException {
        if (url.isEmpty()) {
            var abs = HttpUrl.parse(uri);
            if (abs == null) {
                throw new IOException("地址无效: " + uri);
            }
            return abs;
        }
        return resolve(Arrays.asList(uri.split("/")));
    }

    private static String stripSlash(String s) {
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    // href 可能是完整 URL 也可能只有路径, 统一取出解码后的路径
    private static String hrefPath(String href) throws UnsupportedEncodingException {
        var abs = HttpUrl.parse(href);
        return url_decode(abs != null ? abs.encodedPath() : href);
    }

    // PROPFIND 响应里的一个 <response>
    private static class DavEntry {
        String href;
        boolean collection;
    }

    // 按元素的本地名解析, 不管前缀: 各家服务器的 DAV: 命名空间前缀不一样
    // (Apache/nginx/alist 用 D:, Nextcloud/ownCloud 用 d:, 还有不带前缀的), 认死 <D:href> 会把它们列成空目录.
    // 只取 <response> 的直接子元素 href: <prop> 里的锁信息/principal 也可能带 href
    private static List<DavEntry> parseMultistatus(String xml) throws Exception {
        var out = new ArrayList<DavEntry>();
        var parser = android.util.Xml.newPullParser();
        parser.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
        parser.setInput(new java.io.StringReader(xml));
        DavEntry cur = null;
        int responseDepth = -1;
        for (int ev = parser.getEventType(); ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT; ev = parser.next()) {
            if (ev == org.xmlpull.v1.XmlPullParser.START_TAG) {
                var name = parser.getName().toLowerCase();
                if (name.equals("response")) {
                    cur = new DavEntry();
                    responseDepth = parser.getDepth();
                } else if (cur != null && name.equals("href") && parser.getDepth() == responseDepth + 1) {
                    cur.href = parser.nextText().trim();
                } else if (cur != null && name.equals("collection")) {
                    cur.collection = true;
                }
            } else if (ev == org.xmlpull.v1.XmlPullParser.END_TAG && cur != null
                    && parser.getDepth() == responseDepth && parser.getName().equalsIgnoreCase("response")) {
                if (cur.href != null && !cur.href.isEmpty()) {
                    out.add(cur);
                }
                cur = null;
            }
        }
        return out;
    }

    // 服务器吐出来的 XML 不合规 (未声明的前缀之类) 时的兜底: 正则抠 href, 目录只能靠结尾的 / 判断
    private static final Pattern HREF_FALLBACK = Pattern.compile(
            "<(?:[\\w.-]+:)?href[^>]*>(.*?)</(?:[\\w.-]+:)?href>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static List<DavEntry> parseMultistatusLoosely(String xml) {
        var out = new ArrayList<DavEntry>();
        var matcher = HREF_FALLBACK.matcher(xml);
        while (matcher.find()) {
            var e = new DavEntry();
            e.href = Objects.requireNonNull(matcher.group(1)).trim()
                    .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                    .replace("&apos;", "'").replace("&amp;", "&");
            out.add(e);
        }
        return out;
    }

    @Override
    public List<ListItem> ls(int resource_id, List<String> path) throws Exception {
        var dirs = new ArrayList<ListItem>();
        var dirUrl = resolve(path);
        Request request = new Request.Builder().url(dirUrl).method("PROPFIND", null).addHeader("Depth", "1").addHeader("Authorization", Credentials.basic(username, password)).build();
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new HttpStatusException(response.code(), "ls " + dirUrl);
            }
            if (response.code() == 207) {
                assert response.body() != null;
                String responseBody = response.body().string();
                List<DavEntry> entries;
                try {
                    entries = parseMultistatus(responseBody);
                } catch (Exception e) {
                    entries = parseMultistatusLoosely(responseBody);
                }
                // 响应里有一条是当前目录自己, 要去掉. 按路径比对来找; 对不上
                // (反向代理改了路径前缀之类) 就按惯例认为是第一条
                var self = stripSlash(url_decode(dirUrl.encodedPath()));
                int selfIdx = -1;
                for (int i = 0; i < entries.size() && selfIdx < 0; i++) {
                    if (stripSlash(hrefPath(entries.get(i).href)).equals(self)) {
                        selfIdx = i;
                    }
                }
                if (selfIdx < 0 && !entries.isEmpty()) {
                    selfIdx = 0;
                }
                for (int i = 0; i < entries.size(); i++) {
                    if (i == selfIdx) {
                        continue;
                    }
                    var e = entries.get(i);
                    var content = hrefPath(e.href);
                    var name = stripSlash(content);
                    name = name.substring(name.lastIndexOf('/') + 1);
                    if (name.isEmpty()) {
                        continue;
                    }
                    // 有的服务器目录的 href 不带结尾的 /, 以 resourcetype 里的 <collection/> 为准
                    if (e.collection || content.endsWith("/")) {
                        dirs.add(new ListItem(resource_id, name, ListItem.FileType.Dir));
                    } else if (Books.isBook(name)) {
                        dirs.add(new ListItem(resource_id, name, ListItem.FileType.Epub));
                    }
                }
                return dirs;
            }
        }
        throw new IOException("http 请求失败, 打开目录" + dirUrl);
    }

    @Override
    public String to_json() {
        var map = new HashMap<String, String>();
        map.put("type", "webdav");
        map.put("url", url);
        map.put("username", username);
        map.put("passwd", password);
        Gson gson = new Gson();
        return gson.toJson(map);
    }

    public byte[] open(String uri, Slice slice) throws Exception {
        var slices = new ArrayList<Slice>();
        slices.add(slice);
        return open(uri, slices).get(slice);
    }

    public HashMap<Slice, byte[]> open(String uri, List<Slice> slices) throws Exception {
        var groups = splitForParallel(slices);
        if (groups.size() <= 1) {
            return openOnce(uri, slices);
        }
        var futures = new ArrayList<Future<HashMap<Slice, byte[]>>>();
        for (var g : groups) {
            futures.add(parallel_pool.submit(() -> openOnce(uri, g)));
        }
        var output = new HashMap<Slice, byte[]>();
        Exception failed = null;
        for (var f : futures) {
            try {
                output.putAll(f.get());
            } catch (ExecutionException e) {
                failed = e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
            }
        }
        if (failed != null) {
            throw failed;
        }
        return output;
    }

    // 把多个 slice 按总字节量切成最多 MAX_PARALLEL 组; 按 offset 排序后连续切分, 相邻区间落在同组便于服务器合并
    private List<List<Slice>> splitForParallel(List<Slice> slices) {
        var output = new ArrayList<List<Slice>>();
        if (range_unsupported || slices.size() < 2) {
            output.add(slices);
            return output;
        }
        long total = 0;
        for (var s : slices) {
            if (s.offset == null || s.offset < 0 || s.size == null) {
                // 有后缀/开区间 range 时无法估算大小, 不拆分
                output.add(slices);
                return output;
            }
            total += s.size;
        }
        int groups = (int) Math.min(MAX_PARALLEL, total / BYTES_PER_CONN + 1);
        if (groups <= 1) {
            output.add(slices);
            return output;
        }
        var sorted = new ArrayList<>(slices);
        sorted.sort(Comparator.comparingLong(a -> a.offset));
        long target = (total + groups - 1) / groups;
        var cur = new ArrayList<Slice>();
        long acc = 0;
        for (var s : sorted) {
            cur.add(s);
            acc += s.size;
            if (acc >= target && output.size() < groups - 1) {
                output.add(cur);
                cur = new ArrayList<>();
                acc = 0;
            }
        }
        if (!cur.isEmpty()) {
            output.add(cur);
        }
        return output;
    }

    private HashMap<Slice, byte[]> openOnce(String uri, List<Slice> slices) throws Exception {
        var target = resolve(uri);
        var builder = new Request.Builder().url(target).addHeader("Authorization", Credentials.basic(username, password));
        var sj = new StringJoiner(",");
        for (var slice : slices) {
            sj.add(slice.to_string());
        }
        builder.addHeader("Range", "bytes=" + sj);
        var request = builder.build();
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new HttpStatusException(response.code(), "open " + target);
            }
            {
                assert response.body() != null;
                var bytes = response.body().bytes();
                var contentType = response.header("Content-Type");
                if (contentType != null && contentType.toLowerCase().startsWith("multipart/byteranges")) {
                    return SplitMultipleRanges(bytes, slices);
                }
                if (response.code() == 200) {
                    // 服务器忽略了 Range 头, 返回了整个文件, 在本地按请求切片
                    return sliceLocally(bytes, slices);
                }
                // 单段 206 响应 (无论请求了几段)
                var output = new HashMap<Slice, byte[]>();
                if (slices.size() == 1) {
                    output.put(slices.get(0), bytes);
                    return output;
                }
                var contentRange = response.header("Content-Range");
                var returned = contentRange == null ? null : extractRange(contentRange);
                if (returned != null) {
                    // 服务器把多个 range 合并成一个更大的单段时, 按覆盖关系切回各请求区间
                    var parts = new ArrayList<Map.Entry<Slice, byte[]>>();
                    parts.add(new AbstractMap.SimpleEntry<>(returned, bytes));
                    return assignParts(parts, slices);
                }
                return output;
            }
        }
    }

    // 服务器不支持 Range 而返回整个文件时, 在本地按请求的 offset/size 切片
    private HashMap<Slice, byte[]> sliceLocally(byte[] bytes, List<Slice> slices) {
        range_unsupported = true; // 之后不再做并行拆分, 避免多条连接各自拉全量
        var output = new HashMap<Slice, byte[]>();
        for (var slice : slices) {
            long off = slice.offset;
            if (off < 0) {
                off = bytes.length + off; // 后缀 range, 如 -22
            }
            long size = slice.size == null ? bytes.length - off : slice.size;
            long from = Math.max(0, off);
            long to = Math.min(bytes.length, from + size);
            if (from <= to) {
                output.put(slice, Arrays.copyOfRange(bytes, (int) from, (int) to));
            }
        }
        return output;
    }

    static class Buffer {
        int buffer_index = 0;
        byte[] buffer = new byte[100];

        public int size() {
            return buffer_index;
        }

        void clear() {
            buffer_index = 0;
        }

        boolean StartWithRN() {
            return size() >= 2 && buffer[0] == '\r' && buffer[1] == '\n';
        }

        boolean EndWithRN() {
            return size() >= 2 && buffer[buffer_index - 2] == '\r' && buffer[buffer_index - 1] == '\n';
        }

        void add(byte b) {
            if (buffer_index == buffer.length) {
                // 必须用 copyOf 保留已有内容, 否则扩容会丢弃之前累积的字节
                buffer = Arrays.copyOf(buffer, buffer.length * 3 / 2);
            }
            buffer[buffer_index++] = b;
        }

        private boolean isContentRanges() {
            if (size() < ContentRanges.length) {
                return false;
            }
            for (int i = 0; i < ContentRanges.length; i++) {
                // HTTP 头名大小写不敏感 (RFC 7230), 有的服务器写 content-range
                if (Character.toLowerCase((char) buffer[i]) != Character.toLowerCase((char) ContentRanges[i])) {
                    return false;
                }
            }
            return true;
        }

        String to_string() {
            return new String(buffer, 0, buffer_index, StandardCharsets.US_ASCII);
        }
    }

    private HashMap<Slice, byte[]> SplitMultipleRanges(byte[] bytes, List<Slice> requested) {
        // 先解析出每个分段的实际区间与数据. 注意分段与请求不一定一一对应:
        // RFC 7233 允许服务器把相邻/间距很小的 range 合并成一个更大的分段返回,
        // 而 zip 里相邻条目的数据区间只隔一个几十字节的本地文件头, 极易被合并,
        // 所以不能按 offset 精确配对, 要按覆盖关系分配再裁切
        var parts = new ArrayList<Map.Entry<Slice, byte[]>>();
        var buffer = new Buffer();
        Slice slice = null;
        var idx = 0;
        while (idx < bytes.length) {
            buffer.add(bytes[idx]);
            ++idx;
            if (buffer.EndWithRN()) {
                if (buffer.isContentRanges()) {
                    slice = extractRange(buffer.to_string());
                } else if (buffer.StartWithRN() && slice != null) {
                    // 响应被截断时按实际长度截取, 覆盖判断会筛掉不完整的分段, 避免缓存补零的坏数据
                    var end = Math.min(idx + slice.size, bytes.length);
                    parts.add(new AbstractMap.SimpleEntry<>(slice, Arrays.copyOfRange(bytes, idx, end)));
                    idx += slice.size;
                    slice = null;
                }
                buffer.clear();
            }
        }
        return assignParts(parts, requested);
    }

    // 把服务器返回的分段按覆盖关系分配给请求的 slice: 分段 [pStart, pStart+len) 覆盖请求 [rStart, rEnd) 时裁出精确区间
    private static HashMap<Slice, byte[]> assignParts(List<Map.Entry<Slice, byte[]>> parts, List<Slice> requested) {
        var output = new HashMap<Slice, byte[]>();
        for (var req : requested) {
            if (req.offset == null || req.offset < 0 || req.size == null) {
                continue; // 后缀 range 不会以 multipart 返回, 不在此处理
            }
            long rStart = req.offset;
            long rEnd = rStart + req.size;
            for (var part : parts) {
                var data = part.getValue();
                long pStart = part.getKey().offset;
                if (rStart >= pStart && rEnd <= pStart + data.length) {
                    output.put(req, Arrays.copyOfRange(data, (int) (rStart - pStart), (int) (rEnd - pStart)));
                    break;
                }
            }
        }
        return output;
    }

    private Slice extractRange(String contentRange) {
        // 定义正则表达式模式
        Matcher matcher = pattern_ranges.matcher(contentRange);
        if (matcher.find()) {
            long start = Long.parseLong(Objects.requireNonNull(matcher.group(1)));
            long end = Long.parseLong(Objects.requireNonNull(matcher.group(2)));
            var slice = new Slice();
            slice.offset = start;
            slice.size = Math.toIntExact(end - start + 1);
            return slice;
        }
        return null;
    }
}





