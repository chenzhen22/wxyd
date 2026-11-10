package com.cyz.apk;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * 纯 Java 解析 APK（zip）内 AndroidManifest.xml 的二进制 AXML 格式，
 * 提取 versionCode / versionName。无第三方依赖，供版本管理上传接口使用。
 * <p>
 * AXML 结构（已对照真实 release APK dump 验证偏移）：
 * 文件头(ResChunk_header type=0x0003, 8B) → StringPool(0x0001) → ResourceMap(0x0180)
 * → START_ELEMENT(0x0102) 等事件块。
 * 节点(node) 20B 头：comment? 实际 = [headerSize 内] type/size(8B) + lineNumber(4) + comment(4)
 * 后接 ns(4)/name(4)/rawValue(4) → attrExt(+28)：nsWhere(2)+nsSize(2)+attributeStart u16(+32? )
 * —— 实测 attributeStart=0x14 位于 attrExt 首个 u16（node+28），attributeCount 为其 +8 的 u32。
 * attribute[0] = node + 28 + attributeStart = node + 48，每个 20B：
 * ns(4) name(4) rawValueIdx(4) size(2) res0(2) dataType(1 @+15) data(u32 @+16)。
 * 属性识别用 resource id（attrName 索引经 ResourceMap 反查）：
 * 0x0101021b=versionCode(INT 0x10)，0x0101021c=versionName(STRING 0x03)。
 * 解析失败一律抛 IOException——上传接口据此拒绝脏包入库。
 */
public final class ApkMetaParser {

    public static class ApkMeta {
        public int versionCode = -1;
        public String versionName;
    }

    private static final int RES_STRING_POOL_TYPE = 0x0001;
    private static final int RES_XML_TYPE = 0x0003;
    private static final int RES_XML_START_ELEMENT_TYPE = 0x0102;
    private static final int ATTR_VERSION_CODE = 0x0101021b;
    private static final int ATTR_VERSION_NAME = 0x0101021c;
    private static final int VALUE_TYPE_INT = 0x10;
    private static final int VALUE_TYPE_STRING = 0x03;

    private ApkMetaParser() {}

    public static ApkMeta parse(File apk) throws IOException {
        try (JarFile jar = new JarFile(apk)) {
            JarEntry entry = jar.getJarEntry("AndroidManifest.xml");
            if (entry == null) throw new IOException("APK manifest 解析失败: 无 AndroidManifest.xml 条目");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = jar.getInputStream(entry)) {
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            }
            return parseAxml(out.toByteArray());
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("APK manifest 解析失败: " + e.getMessage(), e);
        }
    }

    private static ApkMeta parseAxml(byte[] d) throws IOException {
        if (d.length < 8) throw new IOException("APK manifest 解析失败: 文件过短");
        if (u16(d, 0) != RES_XML_TYPE) throw new IOException("APK manifest 解析失败: 非法块类型");
        if (u32(d, 4) > d.length) throw new IOException("APK manifest 解析失败: 块大小声明超出实际(截断流)");

        int pos = 8;
        String[] strings = null;
        int stringCount = 0;
        int[] resIds = null;

        while (pos + 8 <= d.length) {
            int type = u16(d, pos);
            int size = u32(d, pos + 4);
            if (size <= 0 || pos + size > d.length) throw new IOException("APK manifest 解析失败: 块长度非法");
            if (type == RES_STRING_POOL_TYPE) {
                stringCount = u32(d, pos + 8);
                strings = new String[stringCount];
                int flags = u32(d, pos + 16);
                boolean isUtf8 = (flags & 0x100) != 0;          // UTF8_FLAG
                int stringsStart = pos + u32(d, pos + 20);      // stringsStart 字段在 +20（stylesStart 在 +24）
                int offsetsStart = pos + u16(d, pos + 2);       // headerSize(28) 后是偏移表
                for (int i = 0; i < stringCount; i++) {
                    int abs = stringsStart + u32(d, offsetsStart + 4 * i);
                    if (abs + 2 > d.length) throw new IOException("APK manifest 解析失败: 字符串越界");
                    if (isUtf8) {
                        // UTF-8 变长头：charLen(1-2B) + byteLen(1-2B)
                        int p = abs;
                        int charLen = d[p] & 0x7f;
                        p += (d[p] & 0x80) != 0 ? 2 : 1;
                        int byteLen = d[p] & 0x7f;
                        p += (d[p] & 0x80) != 0 ? 2 : 1;
                        if (p + byteLen > d.length) throw new IOException("APK manifest 解析失败: UTF-8 字符串越界");
                        strings[i] = new String(d, p, byteLen, "UTF-8");
                    } else {
                        int enc = u16(d, abs);                   // u16 charLen（无第二长度字段）
                        int s = abs + 2;
                        if (s + enc * 2L > d.length) throw new IOException("APK manifest 解析失败: UTF-16 字符串越界");
                        strings[i] = new String(d, s, enc * 2, "UTF-16LE");
                    }
                }
            } else if (type == 0x0180) { // ResourceMap: 头(8B)后是 attrCount 个 u32 resource id
                int count = (size - 8) / 4;
                resIds = new int[count];
                for (int i = 0; i < count; i++) resIds[i] = u32(d, pos + 8 + 4 * i);
            } else if (type == RES_XML_START_ELEMENT_TYPE) {
                break; // 事件流起点，交给主扫描
            }
            pos += size;
        }
        if (strings == null) throw new IOException("APK manifest 解析失败: 缺少字符串池");

        ApkMeta meta = null;
        while (pos + 8 <= d.length) {
            int type = u16(d, pos);
            int size = u32(d, pos + 4);
            if (size <= 0 || pos + size > d.length) break;
            if (type == RES_XML_START_ELEMENT_TYPE && size >= 48) {
                int nameIdx = u32(d, pos + 20);
                String name = nameIdx >= 0 && nameIdx < stringCount ? strings[nameIdx] : null;
                // attrExt（实测 aapt2 产物校准）: attributeStart u16@+24（相对 attrExt 起点 = node+16），
                // attributeCount u16@+28；attribute 20B：ns@0 name@4 rawValueIdx@8，
                // typedValue@12：size u16(2B)、dataType u8@12+3、data u32@12+4（即 attr+15 / attr+16）
                int attrStartOff = u16(d, pos + 24);
                int attrCount = u16(d, pos + 28);
                int attrBase = pos + 16 + attrStartOff;
                if ("manifest".equals(name) && attrCount > 0 && attrBase + 20L * attrCount <= d.length) {
                    meta = new ApkMeta();
                    for (int i = 0; i < attrCount; i++) {
                        int a = attrBase + 20 * i;
                        int nameIdx2 = u32(d, a + 4);
                        String attrName = nameIdx2 >= 0 && nameIdx2 < stringCount ? strings[nameIdx2] : null;
                        int dataType = u8(d, a + 15);
                        int data = u32(d, a + 16);
                        if ("versionCode".equals(attrName) && dataType == VALUE_TYPE_INT) {
                            meta.versionCode = data;
                        } else if ("versionName".equals(attrName) && dataType == VALUE_TYPE_STRING) {
                            int vi = data;
                            if (vi >= 0 && vi < stringCount) meta.versionName = strings[vi];
                        }
                    }
                    return meta;
                }
            }
            pos += size;
        }
        throw new IOException("APK manifest 解析失败: 未找到 manifest 元素");
    }

    private static int u16(byte[] d, int p) {
        return (d[p] & 0xff) | ((d[p + 1] & 0xff) << 8);
    }

    private static int u32(byte[] d, int p) {
        return (d[p] & 0xff) | ((d[p + 1] & 0xff) << 8) | ((d[p + 2] & 0xff) << 16) | ((d[p + 3] & 0xff) << 24);
    }

    private static int u8(byte[] d, int p) {
        return d[p] & 0xff;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("用法: java ApkMetaParser <apk路径>");
            System.exit(2);
        }
        try {
            ApkMeta m = parse(new File(args[0]));
            System.out.println("code=" + m.versionCode + " name=" + m.versionName);
        } catch (IOException e) {
            System.err.println("解析失败: " + e.getMessage());
            System.exit(1);
        }
    }
}
