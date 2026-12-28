/*
 * MouseKeyBridge 1.15.1（macOS）
 * 原有功能：键盘按键 → 鼠标滚轮 / 中键（两套键位、启用键、滚动速度、零延迟/防误触）
 * 新增功能：MouseKeyBridge Air 手机触控板 接收端（UDP 45678、无需配对码、局域网扫描）
 * 1.9.0：每秒向安卓端推送 Mac 硬件状态（CPU/内存/磁盘/网络/负载，T_SYSINFO=0x09）；
 *        手势 gid=8 由“五指按下”迁移为“三指轻点（自定义快捷键）”，配置键兼容旧 gestureFiveFinger。
 * 1.9.1：T_SYSINFO 追加系统盘卷名；手势 gid=8 由“三指轻点”迁移为“四指轻点”，
 *        三指轻点不分配功能，配置键兼容旧 gestureThreeTap/gestureFiveFinger。
 * 1.9.3：网络速率只保留 getifaddrs 32 位回绕安全采集，移除 IFMIB/sysctl 与 netstat 兜底；
 *        移除全部临时诊断日志相关代码。
 * 1.10.0：T_SYSINFO 扩展交换空间、磁盘读写速率、Mac 主机名与运行时间；磁盘名固定 64 字节区，
 *         旧版 Android 仍可读取盘名并忽略后续扩展字段。
 * 1.10.1：修复 sendTypeLocked 固定 160 字节缓冲区无法容纳 180 字节 T_SYSINFO 包导致状态数据被静默丢弃的问题。
 * 1.11.0：T_SYSINFO 追加 ext2 区（内存压力等级、压缩内存、活动网卡与 IPv4）；ext1 保持版本 1，旧版安卓继续兼容。
 * 1.12.0：T_SYSINFO 追加 ext3 区（GPU 利用率、显存已用/总量，来自 IOAccelerator PerformanceStatistics，免 root）。
 * 1.13.0：移除网络采集与显示；T_SYSINFO 追加 ext4 区（按 CPU 排序的前 5 个进程，名称/CPU/内存，系统 ps 枚举，免 root）。
 * 1.13.1：T_SYSINFO 升级为协议 v2（固定 552 字节，彻底删除旧网络字段，不兼容旧版）；
 *         追加 ext5 区上报 CPU/GPU/内存/磁盘品牌与型号（后台只读采集，读不到留空）。
 * 1.13.2：GPU 型号增加 system_profiler SPDisplaysDataType（JSON + 文本）兜底，
 *         解决黑苹果 IOPCIDevice/IOAccelerator 不暴露 model 时 GPU 标签为空；协议不变。
 * 1.13.3：EventTap 扩展监听物理鼠标/触控板活动，过滤 kMkbMagic 合成事件后通过
 *         T_PHYS_POINTER(0x0A) 通知安卓端自动显示信息屏（仅已连接时发送，1.2 秒节流）。
 * 1.14.0：双端全面性能/稳定性/逻辑优化：RemoteManager 状态原子化与同步启停、HELLO 幂等、
 *         状态采样移入独立 sysQ、system_profiler/ps 超时与失败退避、ps 原始字节解析、
 *         BTN/GESTURE 短窗口去重、EventTap 自愈与卡键兜底、按实际时间滚动、设置窗口防抖保存等。
 *         协议（UDP 45678 / 12 字节 MKB1 头 / 552 字节 T_SYSINFO v2）完全不变。
 * 1.15.0：新增安卓三指轻点输入同步：T_TEXT(0x0B) 输入框全文快照分片 + T_TEXT_ACK(0x0C) 确认；
 *         独立 textQ 串行队列按“最长公共前缀”做退格+Unicode 注入（CGEventKeyboardSetUnicodeString），
 *         不阻塞触控板事件，所有注入事件带 kMkbMagic 避免误判为物理指针活动；旧协议完全不变。
 * 1.15.1：新增 T_KEY(0x0D) 远程编辑按键：安卓输入框为空时删除键→Mac Backspace，回车/确认→Mac Return；
 *         按键与文本快照共用有序串行队列（连续文本快照合并、不跨按键合并），回车后重置文本镜像基线；
 *         按键包与 BTN/GESTURE 一样按 seq 短窗口去重；所有注入事件带 kMkbMagic；旧协议不变。
 *
 * 构建：见同目录 build_mac.sh（clang -fobjc-arc -framework Cocoa -framework ApplicationServices -framework IOKit）
 */

#import <Cocoa/Cocoa.h>
#import <ApplicationServices/ApplicationServices.h>
#import <IOKit/IOKitLib.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#include <sys/mount.h>
#include <sys/sysctl.h>
#include <mach/mach.h>
#include <mach/mach_host.h>
#include <mach/mach_port.h>
#include <mach/host_info.h>
#include <mach/vm_statistics.h>
#include <unistd.h>
#include <fcntl.h>
#include <string.h>
#include <stdio.h>
#include <stdlib.h>
#include <math.h>
#include <signal.h>

static const int64_t kMkbMagic = 0x4D4B42;
static const uint8_t kPktHello = 0x01;
static const uint8_t kPktHelloAck = 0x81;
static const uint8_t kPktMove = 0x02;
static const uint8_t kPktBtn = 0x03;
static const uint8_t kPktScroll = 0x04;
static const uint8_t kPktHeartbeat = 0x05;
static const uint8_t kPktDiscover = 0x06;
static const uint8_t kPktAnnounce = 0x07;
static const uint8_t kPktGesture = 0x08;
static const uint8_t kPktSysInfo = 0x09;
static const uint8_t kPktPhysPointer = 0x0A;
static const uint8_t kPktText = 0x0B;
static const uint8_t kPktTextAck = 0x0C;
static const uint8_t kPktKey = 0x0D;
static const int kTextMaxBytes = 32768;
static const int kTextMaxChunks = 64;
static const int kTextChunkMax = 1024;
static const int kKeyBackspace = 1;
static const int kKeyReturn = 2;
static const int kRemoteRecvBufSize = 1280;
static const int kDefaultPort = 45678;
static const CGKeyCode kNoKey = 0xFFFF;

@class AppConfig, Engine, RemoteManager, SettingsController, AppDelegate;

static AppConfig *gConfig = nil;
static Engine *gEngine = nil;
static RemoteManager *gRemote = nil;
static AppDelegate *gDelegate = nil;

static void ApplyConfigChange(void);
static void ShowAlert(NSString *title, NSString *text);
static void NotePhysicalPointerActivity(void);

// ==================== 基础工具 ====================

static uint16_t Rd16(const uint8_t *p) { return (uint16_t)(p[0] | ((uint16_t)p[1] << 8)); }
static uint32_t Rd32(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}
static void Wr16(uint8_t *p, uint16_t v) { p[0] = (uint8_t)(v & 0xff); p[1] = (uint8_t)((v >> 8) & 0xff); }
static void Wr32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v & 0xff); p[1] = (uint8_t)((v >> 8) & 0xff);
    p[2] = (uint8_t)((v >> 16) & 0xff); p[3] = (uint8_t)((v >> 24) & 0xff);
}
static NSString *TrimStr(NSString *s);
static uint32_t ClampU32(uint64_t v) { return v > 0xFFFFFFFFULL ? 0xFFFFFFFFU : (uint32_t)v; }
static NSString *RootVolumeDisplayName(void) {
    static NSString *cached = nil;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        NSString *result = @"系统盘";
        NSURL *url = [NSURL fileURLWithPath:@"/" isDirectory:YES];
        id value = nil;
        NSError *err = nil;
        if ([url getResourceValue:&value forKey:NSURLVolumeNameKey error:&err]
            && [value isKindOfClass:[NSString class]]) {
            NSString *name = TrimStr((NSString *)value);
            if (name.length > 0) result = name;
        }
        cached = result;
    });
    return cached ?: @"系统盘";
}
static NSUInteger WriteUTF8Fixed(NSString *s, uint8_t *dst, NSUInteger maxLen) {
    if (!s || !dst || maxLen == 0) return 0;
    NSMutableString *tmp = [s mutableCopy];
    if (!tmp) return 0;
    NSData *data = [tmp dataUsingEncoding:NSUTF8StringEncoding];
    while (data.length > maxLen && tmp.length > 0) {
        [tmp deleteCharactersInRange:NSMakeRange(tmp.length - 1, 1)];
        data = [tmp dataUsingEncoding:NSUTF8StringEncoding];
    }
    NSUInteger n = MIN(data.length, maxLen);
    if (n > 0) memcpy(dst, data.bytes, n);
    return n;
}
static uint8_t ReadMemoryPressureLevel(void) {
    int level = 0;
    size_t len = sizeof(level);
    if (sysctlbyname("kern.memorystatus_vm_pressure_level", &level, &len, NULL, 0) == 0) {
        if (level == 1 || level == 2 || level == 4) return (uint8_t)level;
    }
    return 0;
}
static BOOL CFDictGetDouble(CFDictionaryRef dict, CFStringRef key, double *outVal) {
    if (!dict || !key || !outVal) return NO;
    CFTypeRef v = CFDictionaryGetValue(dict, key);
    if (!v || CFGetTypeID(v) != CFNumberGetTypeID()) return NO;
    double d = 0;
    if (!CFNumberGetValue((CFNumberRef)v, kCFNumberDoubleType, &d) || !isfinite(d)) return NO;
    *outVal = d;
    return YES;
}
static BOOL CFDictGetInt64(CFDictionaryRef dict, CFStringRef key, int64_t *outVal) {
    if (!dict || !key || !outVal) return NO;
    CFTypeRef v = CFDictionaryGetValue(dict, key);
    if (!v || CFGetTypeID(v) != CFNumberGetTypeID()) return NO;
    long long x = 0;
    if (!CFNumberGetValue((CFNumberRef)v, kCFNumberSInt64Type, &x)) return NO;
    *outVal = (int64_t)x;
    return YES;
}
static BOOL ReadServiceInt64(io_object_t svc, CFStringRef key, int64_t *outVal) {
    if (!outVal) return NO;
    CFTypeRef v = IORegistryEntryCreateCFProperty(svc, key, kCFAllocatorDefault, 0);
    if (!v) return NO;
    BOOL ok = NO;
    if (CFGetTypeID(v) == CFNumberGetTypeID()) {
        long long x = 0;
        if (CFNumberGetValue((CFNumberRef)v, kCFNumberSInt64Type, &x)) {
            *outVal = (int64_t)x;
            ok = YES;
        }
    }
    CFRelease(v);
    return ok;
}
static NSString *ReadServiceString(io_object_t svc, CFStringRef key) {
    if (!svc || !key) return @"";
    CFTypeRef v = IORegistryEntryCreateCFProperty(svc, key, kCFAllocatorDefault, 0);
    if (!v) return @"";
    if (CFGetTypeID(v) == CFStringGetTypeID()) {
        return TrimStr((__bridge_transfer NSString *)v) ?: @"";
    }
    CFRelease(v);
    return @"";
}
static BOOL ReadServiceU32(io_object_t svc, CFStringRef key, uint32_t *outVal) {
    if (!outVal) return NO;
    CFTypeRef v = IORegistryEntryCreateCFProperty(svc, key, kCFAllocatorDefault, 0);
    if (!v) return NO;
    BOOL ok = NO;
    if (CFGetTypeID(v) == CFNumberGetTypeID()) {
        long long x = 0;
        if (CFNumberGetValue((CFNumberRef)v, kCFNumberSInt64Type, &x)) {
            *outVal = (uint32_t)x;
            ok = YES;
        }
    } else if (CFGetTypeID(v) == CFDataGetTypeID() && CFDataGetLength((CFDataRef)v) >= 1) {
        const uint8_t *b = CFDataGetBytePtr((CFDataRef)v);
        CFIndex len = CFDataGetLength((CFDataRef)v);
        if (b) {
            // IOKit 里 vendor-id 常为 2 字节、class-code 常为 4 字节，统一按小端零扩展读取
            uint32_t val = 0;
            for (CFIndex i = 0; i < len && i < 4; i++) {
                val |= ((uint32_t)b[i]) << (8 * i);
            }
            *outVal = val;
            ok = YES;
        }
    }
    CFRelease(v);
    return ok;
}
static NSString *CleanHardwareText(NSString *s) {
    if (!s) return @"";
    NSMutableString *m = [s mutableCopy];
    if (!m) return @"";
    NSArray *pats = @[@"(R)", @"(TM)", @"(r)", @"(tm)"];
    for (NSString *p in pats) {
        [m replaceOccurrencesOfString:p withString:@"" options:NSCaseInsensitiveSearch
                              range:NSMakeRange(0, m.length)];
    }
    while ([m rangeOfString:@"  "].location != NSNotFound) {
        [m replaceOccurrencesOfString:@"  " withString:@" " options:0 range:NSMakeRange(0, m.length)];
    }
    return TrimStr(m);
}
static BOOL IsBadHardwareText(NSString *s) {
    if (!s) return YES;
    NSString *l = [TrimStr(s) lowercaseString];
    if (l.length == 0) return YES;
    if ([l isEqualToString:@"unknown"] || [l isEqualToString:@"not specified"]
        || [l isEqualToString:@"not available"] || [l isEqualToString:@"n/a"]
        || [l isEqualToString:@"none"] || [l isEqualToString:@"null"]
        || [l isEqualToString:@"empty"] || [l isEqualToString:@"generic"]) return YES;
    if ([l rangeOfString:@"unknown"].location != NSNotFound) return YES;
    if ([l rangeOfString:@"not specified"].location != NSNotFound) return YES;
    if ([l rangeOfString:@"to be filled"].location != NSNotFound) return YES;
    if ([l rangeOfString:@"system manufacturer"].location != NSNotFound) return YES;
    if ([l rangeOfString:@"system product"].location != NSNotFound) return YES;
    return NO;
}
static BOOL IsBadGPUModel(NSString *s) {
    if (IsBadHardwareText(s)) return YES;
    NSString *l = [TrimStr(s) lowercaseString];
    return [l isEqualToString:@"display"] || [l isEqualToString:@"gpu"]
        || [l isEqualToString:@"graphics"] || [l isEqualToString:@"vga"]
        || [l isEqualToString:@"display controller"] || [l isEqualToString:@"pci display"];
}
static NSString *CPUBrandModel(void) {
    char buf[256];
    memset(buf, 0, sizeof(buf));
    size_t len = sizeof(buf);
    if (sysctlbyname("machdep.cpu.brand_string", buf, &len, NULL, 0) != 0) return @"";
    buf[sizeof(buf) - 1] = 0;
    NSString *s = CleanHardwareText([NSString stringWithUTF8String:buf]);
    if (s.length == 0) return @"";
    NSRange atRange = [s rangeOfString:@" @ "];
    if (atRange.location != NSNotFound) s = CleanHardwareText([s substringToIndex:atRange.location]);
    while ([s hasSuffix:@" CPU"]) s = CleanHardwareText([s substringToIndex:s.length - 4]);
    while ([s hasSuffix:@" Processor"]) s = CleanHardwareText([s substringToIndex:s.length - 10]);
    return IsBadHardwareText(s) ? @"" : s;
}
static NSString *GPUVendorName(uint32_t vendor) {
    if (vendor == 0x1002) return @"AMD";
    if (vendor == 0x10DE) return @"NVIDIA";
    if (vendor == 0x8086) return @"Intel";
    return @"";
}
static NSString *NormalizeGPUModel(NSString *model, NSString *brand) {
    model = CleanHardwareText(model);
    if (model.length == 0 || IsBadGPUModel(model)) return @"";
    if (brand.length == 0) return model;
    NSString *lower = [model lowercaseString];
    if ([brand isEqualToString:@"AMD"]) {
        if ([lower hasPrefix:@"ati "]) return [@"AMD " stringByAppendingString:[model substringFromIndex:4]];
        if ([lower rangeOfString:@"amd"].location == NSNotFound)
            return [@"AMD " stringByAppendingString:model];
    } else if ([brand isEqualToString:@"NVIDIA"]) {
        if ([lower rangeOfString:@"nvidia"].location == NSNotFound)
            return [@"NVIDIA " stringByAppendingString:model];
    } else if ([brand isEqualToString:@"Intel"]) {
        if ([lower rangeOfString:@"intel"].location == NSNotFound)
            return [@"Intel " stringByAppendingString:model];
    }
    return model;
}
static BOOL LooksLikeGPUText(NSString *s) {
    if (!s) return NO;
    NSString *l = [s lowercaseString];
    NSArray *keys = @[@"radeon", @"geforce", @"nvidia", @"amd", @"intel", @"graphics",
                      @"gpu", @"apple m", @"vega", @"firepro"];
    for (NSString *k in keys) {
        if ([l rangeOfString:k].location != NSNotFound) return YES;
    }
    return NO;
}
static NSData *RunCommandWithTimeout(NSString *exe, NSArray<NSString *> *args, NSTimeInterval timeout) {
    if (exe.length == 0) return nil;
    NSTask *task = [[NSTask alloc] init];
    task.executableURL = [NSURL fileURLWithPath:exe];
    task.arguments = args ?: @[];
    task.environment = @{@"LC_ALL": @"C", @"LANG": @"C"};
    NSPipe *pipe = [NSPipe pipe];
    task.standardOutput = pipe;
    task.standardError = [NSFileHandle fileHandleWithNullDevice];
    task.standardInput = [NSFileHandle fileHandleWithNullDevice];
    NSError *err = nil;
    if (![task launchAndReturnError:&err]) return nil;

    NSFileHandle *readHandle = pipe.fileHandleForReading;
    __block NSMutableData *outData = [NSMutableData data];
    dispatch_semaphore_t readerDone = dispatch_semaphore_create(0);
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
        @autoreleasepool {
            while (YES) {
                NSData *chunk = nil;
                @try {
                    chunk = [readHandle readDataOfLength:4096];
                } @catch (NSException *ex) {
                    (void)ex;
                    break;
                }
                if (chunk.length == 0) break;
                @synchronized (outData) {
                    [outData appendData:chunk];
                }
            }
        }
        dispatch_semaphore_signal(readerDone);
    });

    NSDate *deadline = [NSDate dateWithTimeIntervalSinceNow:timeout];
    BOOL exited = NO;
    while ([deadline timeIntervalSinceNow] > 0) {
        if (!task.isRunning) {
            exited = YES;
            break;
        }
        [NSThread sleepForTimeInterval:0.01];
    }
    if (!exited) {
        [task terminate];
        NSDate *killDeadline = [NSDate dateWithTimeIntervalSinceNow:0.2];
        while (task.isRunning && [killDeadline timeIntervalSinceNow] > 0) {
            [NSThread sleepForTimeInterval:0.01];
        }
        if (task.isRunning) {
            kill(task.processIdentifier, SIGKILL);
        }
        @try {
            [readHandle closeFile];
        } @catch (NSException *ex) {
            (void)ex;
        }
        return nil;
    }
    // 给读取线程一点时间把管道剩余数据读完；子进程异常持有管道时不无限等待
    dispatch_semaphore_wait(readerDone, dispatch_time(DISPATCH_TIME_NOW, (int64_t)(0.6 * NSEC_PER_SEC)));
    NSData *result = nil;
    @synchronized (outData) {
        result = [outData copy];
    }
    return result;
}

static NSData *RunSystemProfiler(NSArray<NSString *> *args) {
    return RunCommandWithTimeout(@"/usr/sbin/system_profiler", args, 5.0);
}
static void CollectDisplayModel(id obj, NSUInteger depth, NSMutableDictionary *out) {
    if (!obj || depth > 10) return;
    if ([obj isKindOfClass:[NSArray class]]) {
        for (id item in (NSArray *)obj) CollectDisplayModel(item, depth + 1, out);
        return;
    }
    if (![obj isKindOfClass:[NSDictionary class]]) return;
    NSDictionary *dict = (NSDictionary *)obj;
    for (id k in dict) {
        if (![k isKindOfClass:[NSString class]]) continue;
        id v = dict[k];
        if (![v isKindOfClass:[NSString class]]) continue;
        NSString *str = CleanHardwareText((NSString *)v);
        if (str.length == 0 || IsBadGPUModel(str)) continue;
        NSString *key = [[(NSString *)k lowercaseString] stringByReplacingOccurrencesOfString:@"_" withString:@""];
        BOOL isModelKey = [key isEqualToString:@"sppcimodel"]
                || [key rangeOfString:@"chipsetmodel"].location != NSNotFound
                || ([key rangeOfString:@"chipset"].location != NSNotFound
                    && [key rangeOfString:@"model"].location != NSNotFound);
        if (isModelKey) {
            id prev = out[@"model"];
            if (prev == nil || (!LooksLikeGPUText((NSString *)prev) && LooksLikeGPUText(str))) {
                out[@"model"] = str;
            }
        } else if ([key isEqualToString:@"name"] || [key isEqualToString:@"sppciname"]) {
            if (LooksLikeGPUText(str) && out[@"fallback"] == nil) out[@"fallback"] = str;
        }
    }
    for (id k in dict) {
        id v = dict[k];
        if ([v isKindOfClass:[NSDictionary class]] || [v isKindOfClass:[NSArray class]]) {
            CollectDisplayModel(v, depth + 1, out);
        }
    }
}
static NSString *ReadDisplayModelOnce(void) {
    NSString *model = @"";
    NSData *data = RunSystemProfiler(@[@"SPDisplaysDataType", @"-json"]);
    BOOL profilerFailed = (data == nil);
    if (data.length > 0) {
        id root = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
        if (root) {
            NSMutableDictionary *out = [NSMutableDictionary dictionary];
            CollectDisplayModel(root, 0, out);
            NSString *m = out[@"model"] ?: out[@"fallback"] ?: @"";
            if (m.length > 0) model = CleanHardwareText(m);
        }
    }
    BOOL textFailed = NO;
    if (model.length == 0 && data != nil) {
        NSData *textData = RunSystemProfiler(@[@"SPDisplaysDataType"]);
        if (textData == nil) textFailed = YES;
        if (textData.length > 0) {
            NSString *text = [[NSString alloc] initWithData:textData encoding:NSUTF8StringEncoding];
            if (text.length > 0) {
                for (NSString *rawLine in [text componentsSeparatedByCharactersInSet:[NSCharacterSet newlineCharacterSet]]) {
                    NSString *line = TrimStr(rawLine);
                    NSRange r = [line rangeOfString:@"Chipset Model:"];
                    if (r.location == NSNotFound) continue;
                    NSString *val = CleanHardwareText([line substringFromIndex:NSMaxRange(r)]);
                    if (val.length > 0 && !IsBadGPUModel(val)) {
                        model = val;
                        break;
                    }
                }
            }
        }
    }
    if (model.length == 0) {
        if (profilerFailed || textFailed) return nil;
        return @"";
    }
    NSString *brand = @"";
    NSString *lower = [model lowercaseString];
    if ([lower rangeOfString:@"amd"].location != NSNotFound
        || [lower rangeOfString:@"ati"].location != NSNotFound
        || [lower rangeOfString:@"radeon"].location != NSNotFound) {
        brand = @"AMD";
    } else if ([lower rangeOfString:@"nvidia"].location != NSNotFound
               || [lower rangeOfString:@"geforce"].location != NSNotFound) {
        brand = @"NVIDIA";
    } else if ([lower rangeOfString:@"intel"].location != NSNotFound) {
        brand = @"Intel";
    }
    return NormalizeGPUModel(model, brand);
}
static NSString *ReadDisplayModel(void) {
    static NSString *cached = nil;
    static CFAbsoluteTime lastAttempt = 0;
    static int failures = 0;
    if (cached.length > 0) return cached;
    CFAbsoluteTime now = CFAbsoluteTimeGetCurrent();
    if (lastAttempt > 0) {
        // 连续失败时指数退避，避免每次连接都启动 system_profiler 卡住硬件采集队列
        int level = failures > 0 ? failures - 1 : 0;
        double backoff = MIN(300.0, 15.0 * (double)(1 << MIN(level, 4)));
        if (now - lastAttempt < backoff) return @"";
    }
    lastAttempt = now;
    NSString *m = ReadDisplayModelOnce();
    if (m.length > 0) {
        cached = m;
        failures = 0;
        return m;
    }
    if (failures < 5) failures++;
    return @"";
}
static NSString *ReadGPUModel(void) {
    io_iterator_t iter = 0;
    NSString *fallbackBrand = @"";
    NSString *result = @"";
    if (IOServiceGetMatchingServices(kIOMainPortDefault, IOServiceMatching("IOPCIDevice"), &iter) == KERN_SUCCESS) {
        io_object_t svc = 0;
        while ((svc = IOIteratorNext(iter)) != 0) {
            uint32_t classCode = 0, vendor = 0;
            BOOL hasClass = ReadServiceU32(svc, CFSTR("class-code"), &classCode);
            ReadServiceU32(svc, CFSTR("vendor-id"), &vendor);
            // IOKit class-code 的 Data 字节序在不同版本/设备下不同：基类 0x03 可能位于高字节(>>24)或次高字节(>>16)；
            // 不再检查最低字节，避免 revision/progIF 恰好为 0x03 的普通 PCI 设备被误判为显卡
            BOOL classDisplay = hasClass && ((((classCode >> 24) & 0xFF) == 0x03)
                    || (((classCode >> 16) & 0xFF) == 0x03));
            NSString *brand = GPUVendorName(vendor);
            NSString *rawModel = ReadServiceString(svc, CFSTR("model"));
            BOOL gpuLike = LooksLikeGPUText(rawModel);
            if (hasClass && !classDisplay && !(brand.length > 0 && gpuLike)) {
                IOObjectRelease(svc);
                continue;
            }
            if (!hasClass && !(brand.length > 0 && gpuLike)) {
                IOObjectRelease(svc);
                continue;
            }
            NSString *model = NormalizeGPUModel(rawModel, brand);
            if (model.length > 0) {
                result = model;
                IOObjectRelease(svc);
                break;
            }
            if (fallbackBrand.length == 0 && brand.length > 0 && (classDisplay || gpuLike)) {
                fallbackBrand = brand;
            }
            IOObjectRelease(svc);
        }
        IOObjectRelease(iter);
    }
    if (result.length > 0) return result;
    // 黑苹果/AMD 等 IOPCIDevice 没有 model 属性时，用系统显卡信息兜底
    result = ReadDisplayModel();
    if (result.length > 0) return result;
    // Apple Silicon / 驱动节点兜底：IOAccelerator 的 model 属性
    if (IOServiceGetMatchingServices(kIOMainPortDefault, IOServiceMatching("IOAccelerator"), &iter) == KERN_SUCCESS) {
        io_object_t svc = 0;
        while ((svc = IOIteratorNext(iter)) != 0) {
            NSString *m = NormalizeGPUModel(ReadServiceString(svc, CFSTR("model")), @"");
            if (m.length > 0) {
                result = m;
                IOObjectRelease(svc);
                break;
            }
            IOObjectRelease(svc);
        }
        IOObjectRelease(iter);
    }
    if (result.length > 0) return result;
    if (fallbackBrand.length > 0) return fallbackBrand;
    return @"";
}
static NSString *StripCapacitySuffix(NSString *s) {
    if (s.length == 0) return @"";
    static NSRegularExpression *re = nil;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        re = [NSRegularExpression regularExpressionWithPattern:@"\\s+\\d+(?:\\.\\d+)?\\s*(?:GB|TB|MB)\\s*$"
                                                       options:NSRegularExpressionCaseInsensitive error:nil];
    });
    NSString *out = s;
    for (int i = 0; i < 4 && out.length > 0; i++) {
        NSRange r = [re rangeOfFirstMatchInString:out options:0 range:NSMakeRange(0, out.length)];
        if (r.location == NSNotFound) break;
        out = TrimStr([out substringToIndex:r.location]);
    }
    return out;
}
static BOOL IsGenericDiskVendor(NSString *v) {
    NSString *l = [v lowercaseString];
    if (l.length == 0) return YES;
    return [l isEqualToString:@"ata"] || [l isEqualToString:@"sata"] || [l isEqualToString:@"nvme"]
        || [l isEqualToString:@"scsi"] || [l isEqualToString:@"disk"] || [l isEqualToString:@"storage"]
        || [l isEqualToString:@"generic"];
}
static NSString *FormatDiskModel(NSString *vendor, NSString *product) {
    product = CleanHardwareText(product);
    vendor = CleanHardwareText(vendor);
    if (IsBadHardwareText(product)) product = @"";
    if (IsBadHardwareText(vendor) || IsGenericDiskVendor(vendor)) vendor = @"";
    product = StripCapacitySuffix(product);
    if (product.length == 0) return vendor.length > 0 ? vendor : @"";
    if (vendor.length > 0 && [product rangeOfString:vendor options:NSCaseInsensitiveSearch].location == NSNotFound) {
        return [NSString stringWithFormat:@"%@ %@", vendor, product];
    }
    return product;
}
static NSString *DiskModelFromService(io_registry_entry_t svc) {
    if (!svc) return @"";
    NSString *product = @"", *vendor = @"";
    CFTypeRef dc = IORegistryEntryCreateCFProperty(svc, CFSTR("Device Characteristics"), kCFAllocatorDefault, 0);
    if (dc && CFGetTypeID(dc) == CFDictionaryGetTypeID()) {
        CFDictionaryRef d = (CFDictionaryRef)dc;
        CFTypeRef pv = CFDictionaryGetValue(d, CFSTR("Product Name"));
        CFTypeRef vv = CFDictionaryGetValue(d, CFSTR("Vendor Name"));
        if (pv && CFGetTypeID(pv) == CFStringGetTypeID()) product = CleanHardwareText((__bridge NSString *)pv);
        if (vv && CFGetTypeID(vv) == CFStringGetTypeID()) vendor = CleanHardwareText((__bridge NSString *)vv);
    }
    if (dc) CFRelease(dc);
    if (product.length == 0) product = ReadServiceString(svc, CFSTR("Product Name"));
    if (product.length == 0) product = ReadServiceString(svc, CFSTR("Device / Media Name"));
    if (product.length == 0) product = ReadServiceString(svc, CFSTR("model"));
    NSString *out = FormatDiskModel(vendor, product);
    if (out.length == 0) out = FormatDiskModel(@"", ReadServiceString(svc, CFSTR("model")));
    return out;
}
static NSString *RootDiskBaseName(void) {
    struct statfs st;
    memset(&st, 0, sizeof(st));
    if (statfs("/", &st) != 0) return @"";
    NSString *src = [NSString stringWithUTF8String:st.f_mntfromname];
    if (src.length == 0) return @"";
    NSString *last = src.lastPathComponent;
    NSRange r = [last rangeOfString:@"disk"];
    if (r.location == NSNotFound) return @"";
    NSUInteger i = NSMaxRange(r);
    NSUInteger start = i;
    while (i < last.length) {
        unichar ch = [last characterAtIndex:i];
        if (ch < '0' || ch > '9') break;
        i++;
    }
    if (i <= start) return @"";
    return [last substringToIndex:i];
}
static NSString *ReadRootDiskModel(void) {
    NSString *base = RootDiskBaseName();
    io_iterator_t iter = 0;
    if (IOServiceGetMatchingServices(kIOMainPortDefault, IOServiceMatching("IOMedia"), &iter) == KERN_SUCCESS) {
        io_object_t svc = 0;
        while ((svc = IOIteratorNext(iter)) != 0) {
            NSString *bsd = ReadServiceString(svc, CFSTR("BSD Name"));
            NSString *partPrefix = base.length > 0 ? [base stringByAppendingString:@"s"] : @"";
            BOOL match = base.length > 0 && bsd.length > 0
                    && ([bsd isEqualToString:base] || [bsd hasPrefix:partPrefix]);
            NSString *found = @"";
            if (match) {
                io_registry_entry_t cur = svc;
                IOObjectRetain(cur);
                for (int depth = 0; depth < 16 && cur; depth++) {
                    NSString *m = DiskModelFromService(cur);
                    if (m.length > 0) { found = m; break; }
                    io_registry_entry_t parent = 0;
                    if (IORegistryEntryGetParentEntry(cur, kIOServicePlane, &parent) != KERN_SUCCESS) parent = 0;
                    IOObjectRelease(cur);
                    cur = parent;
                }
                if (cur) IOObjectRelease(cur);
            }
            IOObjectRelease(svc);
            if (found.length > 0) {
                IOObjectRelease(iter);
                return found;
            }
        }
        IOObjectRelease(iter);
    }
    // 兜底：取第一个能读到的物理存储设备
    if (IOServiceGetMatchingServices(kIOMainPortDefault, IOServiceMatching("IOBlockStorageDevice"), &iter) == KERN_SUCCESS) {
        io_object_t svc = 0;
        while ((svc = IOIteratorNext(iter)) != 0) {
            NSString *m = DiskModelFromService(svc);
            IOObjectRelease(svc);
            if (m.length > 0) {
                IOObjectRelease(iter);
                return m;
            }
        }
        IOObjectRelease(iter);
    }
    return @"";
}
static void ScanMemoryJSON(id obj, NSUInteger depth, NSMutableDictionary *out) {
    if (!obj || depth > 10) return;
    if ([obj isKindOfClass:[NSArray class]]) {
        for (id item in (NSArray *)obj) ScanMemoryJSON(item, depth + 1, out);
        return;
    }
    if (![obj isKindOfClass:[NSDictionary class]]) return;
    NSDictionary *dict = (NSDictionary *)obj;
    NSString *brand = @"", *part = @"";
    for (id k in dict) {
        if (![k isKindOfClass:[NSString class]]) continue;
        id v = dict[k];
        if (![v isKindOfClass:[NSString class]]) continue;
        NSString *str = CleanHardwareText((NSString *)v);
        if (str.length == 0 || IsBadHardwareText(str)) continue;
        NSString *key = [(NSString *)k lowercaseString];
        if ([key rangeOfString:@"manufacturer"].location != NSNotFound) {
            brand = str;
        } else if ([key rangeOfString:@"part"].location != NSNotFound
                   && [key rangeOfString:@"number"].location != NSNotFound) {
            part = str;
        }
    }
    if (brand.length > 0 && out[@"brand"] == nil) out[@"brand"] = brand;
    if (part.length > 0 && out[@"part"] == nil) out[@"part"] = part;
    for (id k in dict) {
        id v = dict[k];
        if ([v isKindOfClass:[NSDictionary class]] || [v isKindOfClass:[NSArray class]]) {
            ScanMemoryJSON(v, depth + 1, out);
        }
    }
}
static NSString *ReadMemoryModuleModelOnce(void) {
    NSData *data = RunSystemProfiler(@[@"SPMemoryDataType", @"-json"]);
    if (data == nil) return nil;
    if (data.length == 0) return @"";
    NSError *jsonErr = nil;
    id root = [NSJSONSerialization JSONObjectWithData:data options:0 error:&jsonErr];
    if (!root) return @"";
    id memRoot = root;
    if ([root isKindOfClass:[NSDictionary class]]) {
        NSDictionary *rd = (NSDictionary *)root;
        if (rd[@"SPMemoryDataType"]) memRoot = rd[@"SPMemoryDataType"];
    }
    NSMutableDictionary *out = [NSMutableDictionary dictionary];
    ScanMemoryJSON(memRoot, 0, out);
    NSString *brand = out[@"brand"] ?: @"";
    NSString *part = out[@"part"] ?: @"";
    if (brand.length == 0 && part.length == 0) return @"";
    if (brand.length > 0 && part.length > 0) {
        if ([part rangeOfString:brand options:NSCaseInsensitiveSearch].location != NSNotFound) return part;
        return [NSString stringWithFormat:@"%@ %@", brand, part];
    }
    return brand.length > 0 ? brand : part;
}
static NSString *ReadMemoryModuleModel(void) {
    static NSString *cached = nil;
    static CFAbsoluteTime lastAttempt = 0;
    static int failures = 0;
    if (cached.length > 0) return cached;
    CFAbsoluteTime now = CFAbsoluteTimeGetCurrent();
    if (lastAttempt > 0) {
        int level = failures > 0 ? failures - 1 : 0;
        double backoff = MIN(300.0, 15.0 * (double)(1 << MIN(level, 4)));
        if (now - lastAttempt < backoff) return @"";
    }
    lastAttempt = now;
    NSString *m = ReadMemoryModuleModelOnce();
    if (m.length > 0) {
        cached = m;
        failures = 0;
        return m;
    }
    if (failures < 5) failures++;
    return @"";
}
// 读取 IOAccelerator 的 GPU 利用率与显存（无需 root；驱动不提供时 util 返回 -1）。
static void ReadGPUInfo(double *utilPct, uint64_t *vramUsedBytes, uint64_t *vramTotalBytes) {
    if (utilPct) *utilPct = -1.0;
    if (vramUsedBytes) *vramUsedBytes = 0;
    if (vramTotalBytes) *vramTotalBytes = 0;
    io_iterator_t iter = 0;
    if (IOServiceGetMatchingServices(kIOMainPortDefault, IOServiceMatching("IOAccelerator"), &iter) != KERN_SUCCESS) return;
    double bestUtil = -1.0;
    uint64_t bestUsed = 0, bestTotal = 0;
    BOOL haveCandidate = NO;
    io_object_t svc = 0;
    while ((svc = IOIteratorNext(iter)) != 0) {
        CFTypeRef prop = IORegistryEntryCreateCFProperty(svc, CFSTR("PerformanceStatistics"), kCFAllocatorDefault, 0);
        double u = -1.0;
        uint64_t used = 0, total = 0;
        if (prop && CFGetTypeID(prop) == CFDictionaryGetTypeID()) {
            CFDictionaryRef dict = (CFDictionaryRef)prop;
            double v = 0;
            if (CFDictGetDouble(dict, CFSTR("Device Utilization %"), &v)
                || CFDictGetDouble(dict, CFSTR("GPU Activity(%)"), &v)
                || CFDictGetDouble(dict, CFSTR("GPU Core Utilization"), &v)
                || CFDictGetDouble(dict, CFSTR("Renderer Utilization %"), &v)) {
                if (v < 0) v = 0;
                if (v > 100) v = 100;
                u = v;
            }
            int64_t tmp = 0;
            if (CFDictGetInt64(dict, CFSTR("inUseVidMemoryBytes"), &tmp)
                || CFDictGetInt64(dict, CFSTR("vramUsedBytes"), &tmp)) {
                if (tmp > 0) used = (uint64_t)tmp;
            }
            int64_t totalMB = 0;
            if (CFDictGetInt64(dict, CFSTR("VRAM,totalMB"), &totalMB) && totalMB > 0) {
                total = (uint64_t)totalMB * 1024ULL * 1024ULL;
            } else if (CFDictGetInt64(dict, CFSTR("vramTotalBytes"), &tmp) && tmp > 0) {
                total = (uint64_t)tmp;
            } else if (used > 0) {
                int64_t freeBytes = 0;
                if (CFDictGetInt64(dict, CFSTR("vramFreeBytes"), &freeBytes) && freeBytes > 0) {
                    total = used + (uint64_t)freeBytes;
                }
            }
        }
        if (prop) CFRelease(prop);
        if (total == 0) {
            int64_t totalMB = 0;
            if (ReadServiceInt64(svc, CFSTR("VRAM,totalMB"), &totalMB) && totalMB > 0) {
                total = (uint64_t)totalMB * 1024ULL * 1024ULL;
            }
        }
        IOObjectRelease(svc);
        if (u >= 0 || total > 0 || used > 0) {
            if (!haveCandidate || u > bestUtil) {
                haveCandidate = YES;
                bestUtil = u;
                bestUsed = used;
                bestTotal = total;
            }
        }
    }
    IOObjectRelease(iter);
    if (haveCandidate) {
        if (utilPct) *utilPct = bestUtil;
        if (vramUsedBytes) *vramUsedBytes = bestUsed;
        if (vramTotalBytes) *vramTotalBytes = bestTotal;
    }
}
static NSString *HostDisplayName(void) {
    static NSString *cached = nil;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        NSString *h = TrimStr([[NSProcessInfo processInfo] hostName]);
        if ([h hasSuffix:@".local"]) h = [h substringToIndex:h.length - 6];
        if (h.length == 0) h = @"Mac";
        cached = [h copy];
    });
    return cached ?: @"Mac";
}
static void ReadSwapUsage(uint64_t *usedBytes, uint64_t *totalBytes) {
    if (usedBytes) *usedBytes = 0;
    if (totalBytes) *totalBytes = 0;
    struct xsw_usage xsu;
    memset(&xsu, 0, sizeof(xsu));
    size_t len = sizeof(xsu);
    if (sysctlbyname("vm.swapusage", &xsu, &len, NULL, 0) == 0) {
        if (usedBytes) *usedBytes = (uint64_t)xsu.xsu_used;
        if (totalBytes) *totalBytes = (uint64_t)xsu.xsu_total;
    }
}
static void ReadDiskIOBytes(uint64_t *readBytes, uint64_t *writeBytes) {
    if (readBytes) *readBytes = 0;
    if (writeBytes) *writeBytes = 0;
    io_iterator_t iter = 0;
    if (IOServiceGetMatchingServices(kIOMainPortDefault, IOServiceMatching("IOBlockStorageDriver"), &iter) != KERN_SUCCESS) return;
    io_object_t svc = 0;
    while ((svc = IOIteratorNext(iter)) != 0) {
        CFTypeRef prop = IORegistryEntryCreateCFProperty(svc, CFSTR("Statistics"), kCFAllocatorDefault, 0);
        if (prop) {
            if (CFGetTypeID(prop) == CFDictionaryGetTypeID()) {
                CFDictionaryRef dict = (CFDictionaryRef)prop;
                CFTypeRef rv = CFDictionaryGetValue(dict, CFSTR("Bytes (Read)"));
                CFTypeRef wv = CFDictionaryGetValue(dict, CFSTR("Bytes (Write)"));
                int64_t r64 = 0, w64 = 0;
                if (rv && CFGetTypeID(rv) == CFNumberGetTypeID()
                    && CFNumberGetValue((CFNumberRef)rv, kCFNumberSInt64Type, &r64) && r64 > 0) {
                    *readBytes += (uint64_t)r64;
                }
                if (wv && CFGetTypeID(wv) == CFNumberGetTypeID()
                    && CFNumberGetValue((CFNumberRef)wv, kCFNumberSInt64Type, &w64) && w64 > 0) {
                    *writeBytes += (uint64_t)w64;
                }
            }
            CFRelease(prop);
        }
        IOObjectRelease(svc);
    }
    IOObjectRelease(iter);
}
static int BuildHeader(uint8_t *buf, uint8_t type, uint16_t seq, uint32_t token) {
    memcpy(buf, "MKB1", 4);
    buf[4] = 1;
    buf[5] = type;
    Wr16(buf + 6, seq);
    Wr32(buf + 8, token);
    return 12;
}
static NSString *TrimStr(NSString *s) {
    if (!s) return @"";
    return [s stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
}
static BOOL ParseBoolStr(NSString *v, BOOL def) {
    NSString *u = [TrimStr(v) lowercaseString];
    if ([u isEqualToString:@"1"] || [u isEqualToString:@"true"] || [u isEqualToString:@"yes"] || [u isEqualToString:@"on"]) return YES;
    if ([u isEqualToString:@"0"] || [u isEqualToString:@"false"] || [u isEqualToString:@"no"] || [u isEqualToString:@"off"]) return NO;
    return def;
}
// ==================== 键名 / 键码 ====================

static CGKeyCode KeyCodeFromName(NSString *name) {
    NSString *s = TrimStr(name);
    if (s.length == 0) return kNoKey;
    NSString *u = [s uppercaseString];
    if ([u hasPrefix:@"KEY0X"]) {
        unsigned v = 0;
        NSScanner *sc = [NSScanner scannerWithString:[u substringFromIndex:5]];
        if ([sc scanHexInt:&v] && [sc isAtEnd]) return (CGKeyCode)v;
        return kNoKey;
    }
    if ([u hasPrefix:@"0X"]) {
        unsigned v = 0;
        NSScanner *sc = [NSScanner scannerWithString:[u substringFromIndex:2]];
        if ([sc scanHexInt:&v] && [sc isAtEnd]) return (CGKeyCode)v;
        return kNoKey;
    }
    static NSDictionary *map = nil;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        map = @{
            @"A": @0, @"S": @1, @"D": @2, @"F": @3, @"H": @4, @"G": @5, @"Z": @6, @"X": @7, @"C": @8, @"V": @9,
            @"B": @11, @"Q": @12, @"W": @13, @"E": @14, @"R": @15, @"Y": @16, @"T": @17,
            @"1": @18, @"2": @19, @"3": @20, @"4": @21, @"6": @22, @"5": @23, @"=": @24, @"9": @25,
            @"7": @26, @"-": @27, @"8": @28, @"0": @29, @"]": @30, @"O": @31, @"U": @32, @"[": @33,
            @"I": @34, @"P": @35, @"RETURN": @36, @"ENTER": @36, @"L": @37, @"J": @38, @"'": @39,
            @"K": @40, @";": @41, @"\\": @42, @",": @43, @"/": @44, @"N": @45, @"M": @46, @".": @47,
            @"TAB": @48, @"SPACE": @49, @"`": @50, @"DELETE": @51, @"BACKSPACE": @51, @"ESC": @53,
            @"ESCAPE": @53, @"RCMD": @54, @"RIGHTCMD": @54, @"LSHIFT": @56, @"LEFTSHIFT": @56,
            @"CAPS": @57, @"CAPSLOCK": @57, @"LOPT": @58, @"LALT": @58, @"LEFTOPT": @58,
            @"LCTRL": @59, @"LEFTCTRL": @59, @"RSHIFT": @60, @"RIGHTSHIFT": @60,
            @"ROPT": @61, @"RALT": @61, @"ROPTION": @61, @"RIGHTOPTION": @61,
            @"RCTRL": @62, @"RIGHTCTRL": @62,
            @"F1": @122, @"F2": @120, @"F3": @99, @"F4": @118, @"F5": @96, @"F6": @97,
            @"F7": @98, @"F8": @100, @"F9": @101, @"F10": @109, @"F11": @103, @"F12": @111,
            @"HOME": @115, @"PAGEUP": @116, @"PGUP": @116, @"FWD DELETE": @117, @"FORWARDDELETE": @117, @"FWDDELETE": @117,
            @"END": @119, @"PAGEDOWN": @121, @"PGDN": @121, @"LEFT": @123, @"→": @124, @"RIGHT": @124,
            @"DOWN": @125, @"↓": @125, @"UP": @126, @"←": @123, @"↑": @126
        };
    });
    NSNumber *n = map[u];
    if (n) return (CGKeyCode)n.intValue;
    if (u.length > 1) {
        NSScanner *sc = [NSScanner scannerWithString:u];
        NSInteger v = 0;
        if ([sc scanInteger:&v] && [sc isAtEnd] && v >= 0 && v <= 255) return (CGKeyCode)v;
    }
    return kNoKey;
}

static NSString *KeyNameForKeyCode(CGKeyCode kc) {
    if (kc == kNoKey) return @"未设置";
    switch (kc) {
        case 0: return @"A"; case 1: return @"S"; case 2: return @"D"; case 3: return @"F"; case 4: return @"H";
        case 5: return @"G"; case 6: return @"Z"; case 7: return @"X"; case 8: return @"C"; case 9: return @"V";
        case 11: return @"B"; case 12: return @"Q"; case 13: return @"W"; case 14: return @"E"; case 15: return @"R";
        case 16: return @"Y"; case 17: return @"T"; case 18: return @"1"; case 19: return @"2"; case 20: return @"3";
        case 21: return @"4"; case 22: return @"6"; case 23: return @"5"; case 24: return @"="; case 25: return @"9";
        case 26: return @"7"; case 27: return @"-"; case 28: return @"8"; case 29: return @"0"; case 30: return @"]";
        case 31: return @"O"; case 32: return @"U"; case 33: return @"["; case 34: return @"I"; case 35: return @"P";
        case 36: return @"Return"; case 37: return @"L"; case 38: return @"J"; case 39: return @"'"; case 40: return @"K";
        case 41: return @";"; case 42: return @"\\"; case 43: return @","; case 44: return @"/"; case 45: return @"N";
        case 46: return @"M"; case 47: return @"."; case 48: return @"Tab"; case 49: return @"Space"; case 50: return @"`";
        case 51: return @"Delete"; case 53: return @"Esc"; case 54: return @"RCmd"; case 56: return @"LShift";
        case 57: return @"CapsLock"; case 58: return @"LOpt"; case 59: return @"LCtrl"; case 60: return @"RShift";
        case 61: return @"RAlt"; case 62: return @"RCtrl";
        case 96: return @"F5"; case 97: return @"F6"; case 98: return @"F7"; case 99: return @"F3"; case 100: return @"F8";
        case 101: return @"F9"; case 103: return @"F11"; case 109: return @"F10"; case 111: return @"F12";
        case 115: return @"Home"; case 116: return @"PageUp"; case 117: return @"FwdDelete"; case 118: return @"F4";
        case 119: return @"End"; case 120: return @"F2"; case 121: return @"PageDown"; case 122: return @"F1";
        case 123: return @"Left"; case 124: return @"Right"; case 125: return @"Down"; case 126: return @"Up";
        default: break;
    }
    return [NSString stringWithFormat:@"Key0x%02X", (unsigned)kc];
}

static const CGEventFlags kMkbModMask = (kCGEventFlagMaskControl | kCGEventFlagMaskAlternate
        | kCGEventFlagMaskShift | kCGEventFlagMaskCommand | kCGEventFlagMaskSecondaryFn);

/** 把修饰键状态 + 主键名拼成组合键字符串，例如 "Ctrl+Up" / "Fn+F11"。 */
static NSString *ComboNameFromFlagsAndKey(CGEventFlags flags, CGKeyCode kc) {
    NSMutableArray *parts = [NSMutableArray array];
    flags &= kMkbModMask;
    if (flags & kCGEventFlagMaskControl) [parts addObject:@"Ctrl"];
    if (flags & kCGEventFlagMaskAlternate) [parts addObject:@"Alt"];
    if (flags & kCGEventFlagMaskShift) [parts addObject:@"Shift"];
    if (flags & kCGEventFlagMaskCommand) [parts addObject:@"Cmd"];
    if (flags & kCGEventFlagMaskSecondaryFn) [parts addObject:@"Fn"];
    [parts addObject:KeyNameForKeyCode(kc)];
    return [parts componentsJoinedByString:@"+"];
}

/** 解析 "Ctrl+Up" / "Alt+Shift+F3" / "Fn+F11" 等组合键字符串；不区分大小写。 */
static BOOL ParseCombo(NSString *str, CGKeyCode *outKey, CGEventFlags *outFlags) {
    NSString *t = TrimStr(str);
    if (t.length == 0) return NO;
    NSArray *parts = [t componentsSeparatedByString:@"+"];
    if (parts.count == 0) return NO;
    CGEventFlags flags = 0;
    for (NSUInteger i = 0; i + 1 < parts.count; i++) {
        NSString *p = [TrimStr(parts[i]) uppercaseString];
        if ([p isEqualToString:@"CTRL"] || [p isEqualToString:@"CONTROL"] || [p isEqualToString:@"⌃"]) flags |= kCGEventFlagMaskControl;
        else if ([p isEqualToString:@"ALT"] || [p isEqualToString:@"OPT"] || [p isEqualToString:@"OPTION"] || [p isEqualToString:@"⌥"]) flags |= kCGEventFlagMaskAlternate;
        else if ([p isEqualToString:@"SHIFT"] || [p isEqualToString:@"⇧"]) flags |= kCGEventFlagMaskShift;
        else if ([p isEqualToString:@"CMD"] || [p isEqualToString:@"COMMAND"] || [p isEqualToString:@"⌘"]) flags |= kCGEventFlagMaskCommand;
        else if ([p isEqualToString:@"FN"]) flags |= kCGEventFlagMaskSecondaryFn;
        else return NO;
    }
    NSString *keyPart = TrimStr(parts[parts.count - 1]);
    CGKeyCode kc = KeyCodeFromName(keyPart);
    if (kc == kNoKey) return NO;
    if (outKey) *outKey = kc;
    if (outFlags) *outFlags = flags;
    return YES;
}

/** 读取 macOS 系统“键盘快捷键”里某个 symbolic hotkey 的组合键；status: 0=成功 1=系统里已关闭 2=未找到/无法解析 */
static NSString *SystemHotkeyCombo(NSDictionary *hot, int sid, int *status) {
    if (status) *status = 2;
    if (![hot isKindOfClass:[NSDictionary class]]) return nil;
    id ent = [hot objectForKey:[NSString stringWithFormat:@"%d", sid]];
    if (![ent isKindOfClass:[NSDictionary class]]) return nil;
    id enObj = [ent objectForKey:@"enabled"];
    BOOL en = [enObj isKindOfClass:[NSNumber class]] ? [enObj boolValue] : NO;
    if (!en) {
        if (status) *status = 1;
        return nil;
    }
    id val = [ent objectForKey:@"value"];
    if (![val isKindOfClass:[NSDictionary class]]) return nil;
    id params = [val objectForKey:@"parameters"];
    if (![params isKindOfClass:[NSArray class]] || [params count] < 3) return nil;
    id kObj = [params objectAtIndex:1];
    id fObj = [params objectAtIndex:2];
    if (![kObj isKindOfClass:[NSNumber class]] || ![fObj isKindOfClass:[NSNumber class]]) return nil;
    NSInteger kc = [kObj integerValue];
    if (kc < 0 || kc > 255) return nil;
    CGEventFlags flags = (CGEventFlags)([fObj unsignedLongLongValue] & (unsigned long long)kMkbModMask);
    if (status) *status = 0;
    return ComboNameFromFlagsAndKey(flags, (CGKeyCode)kc);
}

// ==================== 鼠标事件注入（全部带魔数） ====================

static CGPoint MkbCursorPos(void) {
    CGEventRef e = CGEventCreate(NULL);
    CGPoint p = e ? CGEventGetLocation(e) : CGPointMake(0, 0);
    if (e) CFRelease(e);
    return p;
}

static void PostKeyCombo(CGKeyCode key, CGEventFlags flags) {
    // 手势快捷键使用独立私有事件源，且抬起事件的修饰键恢复为物理键盘真实状态，
    // 避免合成 Ctrl 等虚拟修饰键残留，导致后续触控板左键被 macOS 当成 Ctrl+左键（右键）。
    CGEventSourceRef src = CGEventSourceCreate(kCGEventSourceStatePrivate);
    CGEventFlags physicalFlags = CGEventSourceFlagsState(kCGEventSourceStateHIDSystemState) & kMkbModMask;
    CGEventRef down = CGEventCreateKeyboardEvent(src, key, true);
    CGEventRef up = CGEventCreateKeyboardEvent(src, key, false);
    if (down) {
        CGEventSetFlags(down, flags);
        CGEventSetIntegerValueField(down, kCGEventSourceUserData, kMkbMagic);
        CGEventPost(kCGHIDEventTap, down);
        CFRelease(down);
    }
    if (up) {
        CGEventSetFlags(up, physicalFlags);
        CGEventSetIntegerValueField(up, kCGEventSourceUserData, kMkbMagic);
        CGEventPost(kCGHIDEventTap, up);
        CFRelease(up);
    }
    if (src) CFRelease(src);
}

// 文本同步注入：退格与 Unicode 文本分片均使用独立私有事件源、物理修饰键清零并带 kMkbMagic，
// 不走剪贴板，也不切换前台应用。仅在 textQ 串行队列调用。
static void PostBackspaceKey(void) {
    CGEventSourceRef src = CGEventSourceCreate(kCGEventSourceStatePrivate);
    CGEventRef down = CGEventCreateKeyboardEvent(src, 51, true); // kVK_Delete
    CGEventRef up = CGEventCreateKeyboardEvent(src, 51, false);
    if (down) {
        CGEventSetFlags(down, 0);
        CGEventSetIntegerValueField(down, kCGEventSourceUserData, kMkbMagic);
        CGEventPost(kCGHIDEventTap, down);
        CFRelease(down);
    }
    if (up) {
        CGEventSetFlags(up, 0);
        CGEventSetIntegerValueField(up, kCGEventSourceUserData, kMkbMagic);
        CGEventPost(kCGHIDEventTap, up);
        CFRelease(up);
    }
    if (src) CFRelease(src);
}

static void PostReturnKey(void) {
    CGEventSourceRef src = CGEventSourceCreate(kCGEventSourceStatePrivate);
    CGEventRef down = CGEventCreateKeyboardEvent(src, 36, true); // kVK_Return
    CGEventRef up = CGEventCreateKeyboardEvent(src, 36, false);
    if (down) {
        CGEventSetFlags(down, 0);
        CGEventSetIntegerValueField(down, kCGEventSourceUserData, kMkbMagic);
        CGEventPost(kCGHIDEventTap, down);
        CFRelease(down);
    }
    if (up) {
        CGEventSetFlags(up, 0);
        CGEventSetIntegerValueField(up, kCGEventSourceUserData, kMkbMagic);
        CGEventPost(kCGHIDEventTap, up);
        CFRelease(up);
    }
    if (src) CFRelease(src);
}

static void PostUnicodeChunk(NSString *text, NSRange range) {
    if (!text || range.length == 0 || range.length > 20) return;
    UniChar buf[20];
    NSUInteger n = MIN((NSUInteger)range.length, (NSUInteger)20);
    [text getCharacters:buf range:NSMakeRange(range.location, n)];
    CGEventSourceRef src = CGEventSourceCreate(kCGEventSourceStatePrivate);
    CGEventRef down = CGEventCreateKeyboardEvent(src, 0, true);
    CGEventRef up = CGEventCreateKeyboardEvent(src, 0, false);
    if (down) {
        CGEventKeyboardSetUnicodeString(down, (UniCharCount)n, buf);
        CGEventSetFlags(down, 0);
        CGEventSetIntegerValueField(down, kCGEventSourceUserData, kMkbMagic);
        CGEventPost(kCGHIDEventTap, down);
        CFRelease(down);
    }
    if (up) {
        // 文本只在 keyDown 携带 Unicode 字符串，keyUp 仅用于结束本次按键，避免个别应用重复插入
        CGEventSetFlags(up, 0);
        CGEventSetIntegerValueField(up, kCGEventSourceUserData, kMkbMagic);
        CGEventPost(kCGHIDEventTap, up);
        CFRelease(up);
    }
    if (src) CFRelease(src);
}

// 连续点击计数：本地键盘映射与远程触控板各自独立，避免两路信号互相污染双击状态。
typedef struct {
    int button;
    int count;
    int currentState;
    CFTimeInterval lastTime;
    CGPoint lastPoint;
} MkbClickTracker;

static MkbClickTracker gEngineClickTracker = {-1, 0, 1, 0, {0, 0}};
static MkbClickTracker gRemoteClickTracker = {-1, 0, 1, 0, {0, 0}};
static volatile NSTimeInterval gCachedDoubleClickInterval = 0.5;

// 仅在主线程调用（AppKit 的 NSEvent 非线程安全）
static void RefreshDoubleClickInterval(void) {
    NSTimeInterval v = [NSEvent doubleClickInterval];
    gCachedDoubleClickInterval = (v > 0.05 && v < 5.0) ? v : 0.5;
}

static void ResetClickTracker(MkbClickTracker *tr) {
    if (!tr) return;
    tr->button = -1;
    tr->count = 0;
    tr->currentState = 1;
    tr->lastTime = 0;
    tr->lastPoint = CGPointMake(0, 0);
}

static void ResetRemoteClickState(void) {
    ResetClickTracker(&gRemoteClickTracker);
}

// remoteSource=YES 仅在 RemoteManager 串行队列调用；NO 仅由主线程 Engine 调用
static void PostMouseButton(BOOL down, int button, BOOL remoteSource) {
    CGPoint p = MkbCursorPos();
    MkbClickTracker *tr = remoteSource ? &gRemoteClickTracker : &gEngineClickTracker;
    int clickState = 1;
    if (down) {
        CFTimeInterval now = CFAbsoluteTimeGetCurrent();
        NSTimeInterval doubleInterval = gCachedDoubleClickInterval;
        CGFloat dist = (CGFloat)hypot(p.x - tr->lastPoint.x, p.y - tr->lastPoint.y);
        if (button == tr->button && tr->count > 0
                && now - tr->lastTime <= doubleInterval && dist <= 5.0) {
            tr->count++;
        } else {
            tr->count = 1;
        }
        tr->button = button;
        tr->lastTime = now;
        tr->lastPoint = p;
        tr->currentState = tr->count;
        clickState = tr->count;
    } else {
        clickState = (button == tr->button) ? tr->currentState : 1;
    }

    CGEventType t;
    CGMouseButton mb;
    if (button == 0) { t = down ? kCGEventLeftMouseDown : kCGEventLeftMouseUp; mb = kCGMouseButtonLeft; }
    else if (button == 1) { t = down ? kCGEventRightMouseDown : kCGEventRightMouseUp; mb = kCGMouseButtonRight; }
    else { t = down ? kCGEventOtherMouseDown : kCGEventOtherMouseUp; mb = kCGMouseButtonCenter; }
    CGEventRef e = CGEventCreateMouseEvent(NULL, t, p, mb);
    if (!e) return;
    CGEventSetIntegerValueField(e, kCGEventSourceUserData, kMkbMagic);
    CGEventSetIntegerValueField(e, kCGMouseEventClickState, clickState);
    CGEventPost(kCGHIDEventTap, e);
    CFRelease(e);
}

static void PostWheelLines(int lines) {
    if (lines == 0) return;
    CGEventRef e = CGEventCreateScrollWheelEvent(NULL, kCGScrollEventUnitLine, 1, (int32_t)lines);
    if (!e) return;
    CGEventSetIntegerValueField(e, kCGEventSourceUserData, kMkbMagic);
    CGEventPost(kCGHIDEventTap, e);
    CFRelease(e);
}

// ==================== 配置 ====================

@interface AppConfig : NSObject
@property (atomic) BOOL enabled;
@property (atomic) BOOL autoStart;
@property (atomic) BOOL set1Enabled;
@property (atomic) BOOL set2Enabled;
@property (atomic, copy) NSString *scrollUp;
@property (atomic, copy) NSString *scrollDown;
@property (atomic, copy) NSString *middle;
@property (atomic, copy) NSString *scrollUp2;
@property (atomic, copy) NSString *scrollDown2;
@property (atomic, copy) NSString *middle2;
@property (atomic, copy) NSString *modifierKey;
@property (atomic, copy) NSString *modifierMode; // toggle / hold
@property (atomic) BOOL instantScroll;
@property (atomic) float scrollSpeed;
@property (atomic) BOOL remoteEnabled;
@property (atomic) int remotePort;
@property (atomic) float remoteSpeed;
@property (atomic, copy) NSString *gestureMission;     // 调度中心快捷键（默认 Ctrl+Up）
@property (atomic, copy) NSString *gestureExpose;      // 显示应用窗口（默认 Ctrl+Down）
@property (atomic, copy) NSString *gestureSpaceLeft;   // 左桌面/全屏应用（默认 Ctrl+Left）
@property (atomic, copy) NSString *gestureSpaceRight;  // 右桌面/全屏应用（默认 Ctrl+Right）
@property (atomic, copy) NSString *gestureShowDesktop; // 显示桌面（默认 Fn+F11）
@property (atomic, copy) NSString *gestureStageManager; // 台前调度（无系统默认快捷键，需手动录制）
@property (atomic, copy) NSString *gestureFourTap;  // 四指轻点（默认 Cmd+Q，可自行录制；旧版键名 gestureThreeTap/gestureFiveFinger 自动迁移）

+ (instancetype)loadConfig;
- (void)save;
@end

@implementation AppConfig

- (instancetype)init {
    if ((self = [super init])) {
        _enabled = YES;
        _autoStart = YES;
        _set1Enabled = YES;
        _set2Enabled = NO;
        _scrollUp = @"PageUp";
        _scrollDown = @"PageDown";
        _middle = @"RAlt";
        _scrollUp2 = @"";
        _scrollDown2 = @"";
        _middle2 = @"";
        _modifierKey = @"";
        _modifierMode = @"toggle";
        _instantScroll = YES;
        _scrollSpeed = 1.0f;
        _remoteEnabled = NO;
        _remotePort = kDefaultPort;
        _remoteSpeed = 1.0f;
        _gestureMission = @"Ctrl+Up";
        _gestureExpose = @"Ctrl+Down";
        _gestureSpaceLeft = @"Ctrl+Left";
        _gestureSpaceRight = @"Ctrl+Right";
        _gestureShowDesktop = @"Fn+F11";
        _gestureStageManager = @"";
        _gestureFourTap = @"Cmd+Q";
    }
    return self;
}

+ (instancetype)loadConfig {
    AppConfig *c = [[AppConfig alloc] init];
    NSString *text = [NSString stringWithContentsOfFile:@"/Applications/MouseKeyBridge.ini" encoding:NSUTF8StringEncoding error:NULL];
    NSString *legacyFourTap = nil;
    BOOL hasFourTap = NO;
    if (text) {
        NSArray *lines = [text componentsSeparatedByCharactersInSet:[NSCharacterSet newlineCharacterSet]];
        for (NSString *raw in lines) {
            NSString *line = TrimStr(raw);
            if (line.length == 0 || [line hasPrefix:@"#"] || [line hasPrefix:@";"]) continue;
            NSRange eq = [line rangeOfString:@"="];
            if (eq.location == NSNotFound) continue;
            NSString *k = [TrimStr([line substringToIndex:eq.location]) lowercaseString];
            NSString *v = TrimStr([line substringFromIndex:eq.location + 1]);
            BOOL isKeyField = NO;
            NSString *newKeyVal = v;
            if ([k isEqualToString:@"scrollup"]) { isKeyField = YES; }
            else if ([k isEqualToString:@"scrolldown"]) { isKeyField = YES; }
            else if ([k isEqualToString:@"middle"]) { isKeyField = YES; }
            else if ([k isEqualToString:@"scrollup2"]) { isKeyField = YES; }
            else if ([k isEqualToString:@"scrolldown2"]) { isKeyField = YES; }
            else if ([k isEqualToString:@"middle2"]) { isKeyField = YES; }
            else if ([k isEqualToString:@"modifierkey"]) { isKeyField = YES; }
            if (isKeyField) {
                if (newKeyVal.length == 0 || KeyCodeFromName(newKeyVal) != kNoKey) {
                    if ([k isEqualToString:@"scrollup"]) c.scrollUp = newKeyVal;
                    else if ([k isEqualToString:@"scrolldown"]) c.scrollDown = newKeyVal;
                    else if ([k isEqualToString:@"middle"]) c.middle = newKeyVal;
                    else if ([k isEqualToString:@"scrollup2"]) c.scrollUp2 = newKeyVal;
                    else if ([k isEqualToString:@"scrolldown2"]) c.scrollDown2 = newKeyVal;
                    else if ([k isEqualToString:@"middle2"]) c.middle2 = newKeyVal;
                    else if ([k isEqualToString:@"modifierkey"]) c.modifierKey = newKeyVal;
                }
                continue;
            }
            if ([k isEqualToString:@"enabled"]) c.enabled = ParseBoolStr(v, YES);
            else if ([k isEqualToString:@"autostart"]) c.autoStart = ParseBoolStr(v, YES);
            else if ([k isEqualToString:@"set1enabled"]) c.set1Enabled = ParseBoolStr(v, YES);
            else if ([k isEqualToString:@"set2enabled"]) c.set2Enabled = ParseBoolStr(v, NO);
            else if ([k isEqualToString:@"instantscroll"]) c.instantScroll = ParseBoolStr(v, YES);
            else if ([k isEqualToString:@"modifiermode"]) c.modifierMode = [[v lowercaseString] isEqualToString:@"hold"] ? @"hold" : @"toggle";
            else if ([k isEqualToString:@"scrollspeed"]) { float f = [v floatValue]; if (f >= 0.5f && f <= 5.0f) c.scrollSpeed = f; }
            else if ([k isEqualToString:@"remoteenabled"]) c.remoteEnabled = ParseBoolStr(v, NO);
            else if ([k isEqualToString:@"remoteport"]) { int p = [v intValue]; if (p >= 1024 && p <= 65535) c.remotePort = p; }
            else if ([k isEqualToString:@"remotespeed"]) { float f = [v floatValue]; if (f >= 0.5f && f <= 2.0f) c.remoteSpeed = f; }
            else if ([k isEqualToString:@"gesturemission"]) { if (ParseCombo(v, NULL, NULL)) c.gestureMission = v; }
            else if ([k isEqualToString:@"gestureexpose"]) { if (ParseCombo(v, NULL, NULL)) c.gestureExpose = v; }
            else if ([k isEqualToString:@"gesturespaceleft"]) { if (ParseCombo(v, NULL, NULL)) c.gestureSpaceLeft = v; }
            else if ([k isEqualToString:@"gesturespaceright"]) { if (ParseCombo(v, NULL, NULL)) c.gestureSpaceRight = v; }
            else if ([k isEqualToString:@"gestureshowdesktop"]) { if (ParseCombo(v, NULL, NULL)) c.gestureShowDesktop = v; }
            else if ([k isEqualToString:@"gesturestagemanager"]) { if (ParseCombo(v, NULL, NULL)) c.gestureStageManager = v; }
            else if ([k isEqualToString:@"gesturefourtap"]) { if (ParseCombo(v, NULL, NULL)) { c.gestureFourTap = v; hasFourTap = YES; } }
            else if ([k isEqualToString:@"gesturethreetap"]) { if (ParseCombo(v, NULL, NULL)) legacyFourTap = v; } // 兼容 v1.6.0/1.9.0 三指轻点配置
            else if ([k isEqualToString:@"gesturefivefinger"]) { if (ParseCombo(v, NULL, NULL)) legacyFourTap = v; } // 兼容更早五指配置
        }
    }
    if (!hasFourTap && legacyFourTap.length > 0) c.gestureFourTap = legacyFourTap;
    if (c.modifierMode.length == 0) c.modifierMode = @"toggle";
    return c;
}

- (void)save {
    NSMutableString *s = [NSMutableString string];
    [s appendFormat:@"enabled=%d\n", self.enabled ? 1 : 0];
    [s appendFormat:@"autoStart=%d\n", self.autoStart ? 1 : 0];
    [s appendFormat:@"set1Enabled=%d\n", self.set1Enabled ? 1 : 0];
    [s appendFormat:@"scrollUp=%@\n", self.scrollUp ?: @""];
    [s appendFormat:@"scrollDown=%@\n", self.scrollDown ?: @""];
    [s appendFormat:@"middle=%@\n", self.middle ?: @""];
    [s appendFormat:@"set2Enabled=%d\n", self.set2Enabled ? 1 : 0];
    [s appendFormat:@"scrollUp2=%@\n", self.scrollUp2 ?: @""];
    [s appendFormat:@"scrollDown2=%@\n", self.scrollDown2 ?: @""];
    [s appendFormat:@"middle2=%@\n", self.middle2 ?: @""];
    [s appendFormat:@"modifierKey=%@\n", self.modifierKey ?: @""];
    [s appendFormat:@"modifierMode=%@\n", self.modifierMode ?: @"toggle"];
    [s appendFormat:@"instantScroll=%d\n", self.instantScroll ? 1 : 0];
    [s appendFormat:@"scrollSpeed=%.2f\n", self.scrollSpeed];
    [s appendFormat:@"remoteEnabled=%d\n", self.remoteEnabled ? 1 : 0];
    [s appendFormat:@"remotePort=%d\n", self.remotePort];
    [s appendFormat:@"remoteSpeed=%.2f\n", self.remoteSpeed];
    [s appendFormat:@"gestureMission=%@\n", self.gestureMission ?: @"Ctrl+Up"];
    [s appendFormat:@"gestureExpose=%@\n", self.gestureExpose ?: @"Ctrl+Down"];
    [s appendFormat:@"gestureSpaceLeft=%@\n", self.gestureSpaceLeft ?: @"Ctrl+Left"];
    [s appendFormat:@"gestureSpaceRight=%@\n", self.gestureSpaceRight ?: @"Ctrl+Right"];
    [s appendFormat:@"gestureShowDesktop=%@\n", self.gestureShowDesktop ?: @"Fn+F11"];
    [s appendFormat:@"gestureStageManager=%@\n", self.gestureStageManager ?: @""];
    [s appendFormat:@"gestureFourTap=%@\n", self.gestureFourTap ?: @"Cmd+Q"];
    [s writeToFile:@"/Applications/MouseKeyBridge.ini" atomically:YES encoding:NSUTF8StringEncoding error:NULL];
}

@end

// ==================== 开机自启动（LaunchAgent，macOS 12–15） ====================

static NSString *AutoStartPlistPath(void) {
    return [NSHomeDirectory() stringByAppendingPathComponent:@"Library/LaunchAgents/com.fanshuo.mousekeybridge.plist"];
}

static NSString *AutoStartExecutablePath(void) {
    NSString *installed = @"/Applications/MouseKeyBridge.app/Contents/MacOS/MouseKeyBridge";
    if ([[NSFileManager defaultManager] isExecutableFileAtPath:installed]) return installed;
    NSString *exe = [[NSBundle mainBundle] executablePath];
    return exe.length > 0 ? exe : installed;
}

// 按当前配置写入或删除 LaunchAgent；文件存在时每次启动都会覆盖修正旧版 1.6 遗留的 plist。
static void SyncAutoStartPlist(void) {
    NSString *path = AutoStartPlistPath();
    NSFileManager *fm = [NSFileManager defaultManager];
    if (!gConfig.autoStart) {
        [fm removeItemAtPath:path error:NULL];
        return;
    }
    NSString *dir = [path stringByDeletingLastPathComponent];
    [fm createDirectoryAtPath:dir withIntermediateDirectories:YES attributes:nil error:NULL];
    NSDictionary *plist = @{
        @"Label": @"com.fanshuo.mousekeybridge",
        @"ProgramArguments": @[AutoStartExecutablePath()],
        @"RunAtLoad": @YES,
    };
    [plist writeToFile:path atomically:YES];
}

// 触控板手势 → macOS 系统手势（组合键可在设置窗口自定义；启动台直接打开 app）
static void PostConfiguredCombo(NSString *combo, NSString *fallback) {
    CGKeyCode key = kNoKey;
    CGEventFlags flags = 0;
    if (!ParseCombo(combo, &key, &flags)) {
        if (!ParseCombo(fallback, &key, &flags)) return;
    }
    PostKeyCombo(key, flags);
}

// 1 调度中心 2 显示应用窗口 3 左空间 4 右空间 5 启动台 6 显示桌面 7 台前调度 8 四指轻点（自定义快捷键，默认 Cmd+Q；原五指/三指）
static void PostMacGesture(int gid) {
    switch (gid) {
        case 1: PostConfiguredCombo(gConfig.gestureMission, @"Ctrl+Up"); break;
        case 2: PostConfiguredCombo(gConfig.gestureExpose, @"Ctrl+Down"); break;
        case 3: PostConfiguredCombo(gConfig.gestureSpaceLeft, @"Ctrl+Left"); break;
        case 4: PostConfiguredCombo(gConfig.gestureSpaceRight, @"Ctrl+Right"); break;
        case 5: {
            dispatch_async(dispatch_get_main_queue(), ^{
                NSURL *url = [NSURL fileURLWithPath:@"/System/Applications/Launchpad.app"];
                if ([[NSFileManager defaultManager] fileExistsAtPath:url.path]) {
                    [[NSWorkspace sharedWorkspace] openApplicationAtURL:url
                                                          configuration:[NSWorkspaceOpenConfiguration configuration]
                                                      completionHandler:nil];
                }
            });
            break;
        }
        case 6: PostConfiguredCombo(gConfig.gestureShowDesktop, @"Fn+F11"); break;
        case 7: PostConfiguredCombo(gConfig.gestureStageManager, @""); break;
        case 8: PostConfiguredCombo(gConfig.gestureFourTap, @"Cmd+Q"); break;
        default: break;
    }
}

// ==================== 键盘映射引擎 ====================

@interface Engine : NSObject
@property (nonatomic, readonly) BOOL capturing;
@property (nonatomic, readonly) BOOL modifierActive;
- (void)start;
- (void)shutdown;
- (void)refreshFromConfig;
- (void)cleanupAll;
- (void)cleanupSet1;
- (void)beginCapture:(NSInteger)target;
- (void)cancelCapture;
- (CGEventRef)handleEvent:(CGEventType)type event:(CGEventRef)event;
@end

static CGEventRef MkbTapCallback(CGEventTapProxy proxy, CGEventType type, CGEventRef event, void *refcon);
static void PostEngineStateChanged(void);

@implementation Engine {
    CFMachPortRef eventTap;
    CFRunLoopSourceRef tapSource;
    NSTimer *retryTimer;
    NSTimer *scrollTimer;
    NSTimer *scrollDelayTimer;
    BOOL capturing;
    NSInteger captureTarget;

    CGKeyCode kUp, kDown, kMid, kUp2, kDown2, kMid2, kMod;

    BOOL modPhysDown;
    BOOL modActive;
    BOOL heldUp;
    BOOL heldDown;
    int scrollDir;          // 0 无, 1 上, -1 下
    int scrollOwner;        // 0 无, 1 第一套, 2 第二套
    int middleOwner;
    BOOL middleDown;
    double scrollHeldTime;
    double scrollAcc;
    CFTimeInterval scrollLastTickTime;
}

- (instancetype)init {
    if ((self = [super init])) {
        kUp = kDown = kMid = kUp2 = kDown2 = kMid2 = kMod = kNoKey;
        captureTarget = -1;
    }
    return self;
}

- (BOOL)capturing { return capturing; }
- (BOOL)modifierActive { return modActive; }

- (void)start {
    [self refreshFromConfig];
    [self installTapIfNeeded];
    retryTimer = [NSTimer timerWithTimeInterval:2.0 target:self selector:@selector(retryTap:) userInfo:nil repeats:YES];
    [[NSRunLoop mainRunLoop] addTimer:retryTimer forMode:NSRunLoopCommonModes];
}

- (void)retryTap:(NSTimer *)t {
    [self reconcileHeldState];
    if (!eventTap) {
        [self installTapIfNeeded];
        return;
    }
    if (!CGEventTapIsEnabled(eventTap)) {
        CGEventTapEnable(eventTap, YES);
        if (!CGEventTapIsEnabled(eventTap)) {
            // 仍不可用：重建 EventTap，避免权限/系统异常后永久失效
            [self tearDownTap];
            [self installTapIfNeeded];
        }
    }
}

// 兜底检查：若系统在 EventTap 失效期间漏发了按键抬起，避免滚动/中键/启用键卡住
- (void)reconcileHeldState {
    if (!gConfig.enabled) return;
    CGEventSourceStateID hid = kCGEventSourceStateHIDSystemState;
    if (scrollDir != 0 && scrollOwner != 0) {
        BOOL up = scrollDir > 0;
        CGKeyCode k = scrollOwner == 1 ? (up ? kUp : kDown) : (up ? kUp2 : kDown2);
        if (k == kNoKey || !CGEventSourceKeyState(hid, k)) {
            [self stopScrollAll];
            heldUp = NO;
            heldDown = NO;
        }
    }
    if (middleDown) {
        CGKeyCode k = middleOwner == 1 ? kMid : kMid2;
        if (k == kNoKey || !CGEventSourceKeyState(hid, k)) {
            middleDown = NO;
            middleOwner = 0;
            PostMouseButton(NO, 2, NO);
        }
    }
    if (modPhysDown && (kMod == kNoKey || !CGEventSourceKeyState(hid, kMod))) {
        modPhysDown = NO;
        if ([gConfig.modifierMode isEqualToString:@"hold"] && modActive) {
            modActive = NO;
            [self cleanupSet1];
            PostEngineStateChanged();
        }
    }
}

- (void)installTapIfNeeded {
    if (eventTap) return;
    CGEventMask mask = (CGEventMask)((1ULL << kCGEventKeyDown) | (1ULL << kCGEventKeyUp) | (1ULL << kCGEventFlagsChanged));
    // 监听物理鼠标/触控板活动（带 kMkbMagic 的合成事件在回调中过滤）
    mask |= (CGEventMask)((1ULL << kCGEventMouseMoved)
            | (1ULL << kCGEventLeftMouseDown) | (1ULL << kCGEventLeftMouseUp)
            | (1ULL << kCGEventRightMouseDown) | (1ULL << kCGEventRightMouseUp)
            | (1ULL << kCGEventOtherMouseDown) | (1ULL << kCGEventOtherMouseUp)
            | (1ULL << kCGEventLeftMouseDragged) | (1ULL << kCGEventRightMouseDragged)
            | (1ULL << kCGEventOtherMouseDragged) | (1ULL << kCGEventScrollWheel));
    eventTap = CGEventTapCreate(kCGHIDEventTap, kCGHeadInsertEventTap, kCGEventTapOptionDefault, mask, MkbTapCallback, (__bridge void *)self);
    if (!eventTap) {
        eventTap = CGEventTapCreate(kCGSessionEventTap, kCGHeadInsertEventTap, kCGEventTapOptionDefault, mask, MkbTapCallback, (__bridge void *)self);
    }
    if (!eventTap) return;
    tapSource = CFMachPortCreateRunLoopSource(kCFAllocatorDefault, eventTap, 0);
    CFRunLoopAddSource(CFRunLoopGetMain(), tapSource, kCFRunLoopCommonModes);
    CGEventTapEnable(eventTap, YES);
}

- (void)tearDownTap {
    if (tapSource) {
        CFRunLoopRemoveSource(CFRunLoopGetMain(), tapSource, kCFRunLoopCommonModes);
        CFRelease(tapSource);
        tapSource = NULL;
    }
    if (eventTap) {
        CFMachPortInvalidate(eventTap);
        CFRelease(eventTap);
        eventTap = NULL;
    }
}

- (void)shutdown {
    [retryTimer invalidate];
    retryTimer = nil;
    [self stopScrollTimerOnly];
    [self cleanupAll];
    [self tearDownTap];
}

- (void)refreshFromConfig {
    kUp = KeyCodeFromName(gConfig.scrollUp);
    kDown = KeyCodeFromName(gConfig.scrollDown);
    kMid = KeyCodeFromName(gConfig.middle);
    kUp2 = KeyCodeFromName(gConfig.scrollUp2);
    kDown2 = KeyCodeFromName(gConfig.scrollDown2);
    kMid2 = KeyCodeFromName(gConfig.middle2);
    kMod = KeyCodeFromName(gConfig.modifierKey);
    // 配置变更/重建映射后清理滚动、中键与启用键状态，防止旧键位残留卡键
    [self cleanupAll];
}

- (BOOL)gate1Active {
    if (!gConfig.enabled || !gConfig.set1Enabled) return NO;
    if (kMod != kNoKey && !modActive) return NO;
    return YES;
}

- (void)beginCapture:(NSInteger)target {
    captureTarget = target;
    capturing = YES;
    PostEngineStateChanged();
}

- (void)finishCapture:(CGKeyCode)kc {
    NSString *name = KeyNameForKeyCode(kc);
    switch (captureTarget) {
        case 0: gConfig.modifierKey = name; break;
        case 1: gConfig.scrollUp = name; break;
        case 2: gConfig.scrollDown = name; break;
        case 3: gConfig.middle = name; break;
        case 4: gConfig.scrollUp2 = name; break;
        case 5: gConfig.scrollDown2 = name; break;
        case 6: gConfig.middle2 = name; break;
        default: break;
    }
    capturing = NO;
    captureTarget = -1;
    [gConfig save];
    [self refreshFromConfig];
    PostEngineStateChanged();
    [[NSNotificationCenter defaultCenter] postNotificationName:@"MKBConfigChanged" object:nil];
}

- (void)finishComboCapture:(CGKeyCode)kc flags:(CGEventFlags)flags {
    NSString *name = ComboNameFromFlagsAndKey(flags, kc);
    switch (captureTarget) {
        case 7: gConfig.gestureMission = name; break;
        case 8: gConfig.gestureExpose = name; break;
        case 9: gConfig.gestureSpaceLeft = name; break;
        case 10: gConfig.gestureSpaceRight = name; break;
        case 11: gConfig.gestureShowDesktop = name; break;
        case 12: gConfig.gestureStageManager = name; break;
        case 13: gConfig.gestureFourTap = name; break;
        default: break;
    }
    capturing = NO;
    captureTarget = -1;
    [gConfig save];
    PostEngineStateChanged();
    [[NSNotificationCenter defaultCenter] postNotificationName:@"MKBConfigChanged" object:nil];
}

- (void)cancelCapture {
    capturing = NO;
    captureTarget = -1;
    PostEngineStateChanged();
    [[NSNotificationCenter defaultCenter] postNotificationName:@"MKBConfigChanged" object:nil];
}

- (CGEventRef)handleEvent:(CGEventType)type event:(CGEventRef)event {
    if (type == kCGEventTapDisabledByTimeout || type == kCGEventTapDisabledByUserInput) {
        if (eventTap) CGEventTapEnable(eventTap, YES);
        return event;
    }
    if (CGEventGetIntegerValueField(event, kCGEventSourceUserData) == kMkbMagic) return event;
    if (type == kCGEventMouseMoved || type == kCGEventLeftMouseDown || type == kCGEventLeftMouseUp
        || type == kCGEventRightMouseDown || type == kCGEventRightMouseUp
        || type == kCGEventOtherMouseDown || type == kCGEventOtherMouseUp
        || type == kCGEventLeftMouseDragged || type == kCGEventRightMouseDragged
        || type == kCGEventOtherMouseDragged || type == kCGEventScrollWheel) {
        NotePhysicalPointerActivity();
        return event;
    }
    BOOL isDown = (type == kCGEventKeyDown);
    BOOL isUp = (type == kCGEventKeyUp);
    BOOL isFlags = (type == kCGEventFlagsChanged);
    if (!isDown && !isUp && !isFlags) return event;
    CGKeyCode kc = (CGKeyCode)CGEventGetIntegerValueField(event, kCGKeyboardEventKeycode);

    if (capturing) {
        if (captureTarget >= 7) {
            // 组合键录制（7..13 = 手势快捷键）：等待非修饰主键，修饰键状态取自事件 flags
            if (isFlags) return NULL;
            if (isDown) {
                if (CGEventGetIntegerValueField(event, kCGKeyboardEventAutorepeat)) return NULL;
                if (kc == 53) { [self cancelCapture]; return NULL; }
                CGEventFlags fl = CGEventGetFlags(event) & kMkbModMask;
                [self finishComboCapture:kc flags:fl];
            }
            return NULL;
        }
        if (isFlags) {
            BOOL downNow = CGEventSourceKeyState(kCGEventSourceStateHIDSystemState, kc);
            if (downNow) [self finishCapture:kc];
            return NULL;
        }
        if (isDown) {
            if (CGEventGetIntegerValueField(event, kCGKeyboardEventAutorepeat)) return NULL;
            if (kc == 53) { [self cancelCapture]; return NULL; }
            [self finishCapture:kc];
        }
        return NULL;
    }

    if (!gConfig.enabled) return event;

    // 启用键优先，且完全拦截
    if (kMod != kNoKey && kc == kMod) {
        BOOL hold = [gConfig.modifierMode isEqualToString:@"hold"];
        if (isDown) {
            if (!modPhysDown) {
                modPhysDown = YES;
                if (hold) modActive = YES;
                else modActive = !modActive;
                if (![self gate1Active]) [self cleanupSet1];
                PostEngineStateChanged();
            }
            return NULL;
        }
        if (isUp) {
            if (modPhysDown) {
                modPhysDown = NO;
                if (hold) { modActive = NO; [self cleanupSet1]; }
                PostEngineStateChanged();
            }
            return NULL;
        }
        if (isFlags) {
            BOOL downNow = CGEventSourceKeyState(kCGEventSourceStateHIDSystemState, kc);
            if (downNow && !modPhysDown) {
                modPhysDown = YES;
                if (hold) modActive = YES;
                else modActive = !modActive;
                if (![self gate1Active]) [self cleanupSet1];
                PostEngineStateChanged();
            } else if (!downNow && modPhysDown) {
                modPhysDown = NO;
                if (hold) { modActive = NO; [self cleanupSet1]; }
                PostEngineStateChanged();
            }
            return NULL;
        }
        return NULL;
    }
    if (isFlags) return event;

    // 匹配映射（第一套优先）
    int action = 0; // 1 上滚, 2 下滚, 3 中键
    int owner = 0;
    if ([self gate1Active]) {
        if (kUp != kNoKey && kc == kUp) { action = 1; owner = 1; }
        else if (kDown != kNoKey && kc == kDown) { action = 2; owner = 1; }
        else if (kMid != kNoKey && kc == kMid) { action = 3; owner = 1; }
    }
    if (action == 0 && gConfig.set2Enabled) {
        if (kUp2 != kNoKey && kc == kUp2) { action = 1; owner = 2; }
        else if (kDown2 != kNoKey && kc == kDown2) { action = 2; owner = 2; }
        else if (kMid2 != kNoKey && kc == kMid2) { action = 3; owner = 2; }
    }
    if (action == 0) return event;

    if (isDown) {
        if (CGEventGetIntegerValueField(event, kCGKeyboardEventAutorepeat)) return NULL;
        if (action == 1) [self scrollKeyDown:YES owner:owner];
        else if (action == 2) [self scrollKeyDown:NO owner:owner];
        else [self middleKeyDown:owner];
        return NULL;
    }
    if (isUp) {
        if (action == 1) [self scrollKeyUp:YES];
        else if (action == 2) [self scrollKeyUp:NO];
        else [self middleKeyUp:owner];
        return NULL;
    }
    return event;
}

- (void)scrollKeyDown:(BOOL)up owner:(int)owner {
    if (up) heldUp = YES; else heldDown = YES;
    [self stopScrollTimerOnly];
    scrollDir = up ? 1 : -1;
    scrollOwner = owner;
    scrollHeldTime = 0;
    scrollAcc = 0;
    if (gConfig.instantScroll) {
        [self emitInitialNotch];
        [self startScrollTimer];
    } else {
        scrollDelayTimer = [NSTimer timerWithTimeInterval:0.06 target:self selector:@selector(scrollDelayFired:) userInfo:nil repeats:NO];
        [[NSRunLoop mainRunLoop] addTimer:scrollDelayTimer forMode:NSRunLoopCommonModes];
    }
}

- (void)scrollDelayFired:(NSTimer *)t {
    scrollDelayTimer = nil;
    if (scrollDir == 0) return;
    [self emitInitialNotch];
    [self startScrollTimer];
}

- (void)emitInitialNotch {
    scrollAcc += 1.0 * (double)gConfig.scrollSpeed;
    int lines = (int)scrollAcc;
    scrollAcc -= lines;
    if (lines != 0) PostWheelLines(lines * scrollDir);
}

- (void)startScrollTimer {
    if (scrollTimer) return;
    scrollHeldTime = 0;
    scrollLastTickTime = CFAbsoluteTimeGetCurrent();
    scrollTimer = [NSTimer timerWithTimeInterval:0.02 target:self selector:@selector(scrollTick:) userInfo:nil repeats:YES];
    [[NSRunLoop mainRunLoop] addTimer:scrollTimer forMode:NSRunLoopCommonModes];
}

- (void)scrollTick:(NSTimer *)t {
    if (scrollDir == 0) { [self stopScrollTimerOnly]; return; }
    // NSTimer 在系统卡顿/休眠后会漂移，按实际经过时间计算，避免累计滚动量跳变
    CFTimeInterval now = CFAbsoluteTimeGetCurrent();
    double dt = now - scrollLastTickTime;
    scrollLastTickTime = now;
    if (dt < 0.005) dt = 0.005;
    if (dt > 0.10) dt = 0.10;
    scrollHeldTime += dt;
    double rate = 16.0 + 70.0 * (1.0 - exp(-scrollHeldTime * 1.8));
    scrollAcc += rate * dt * (double)gConfig.scrollSpeed;
    int lines = (int)scrollAcc;
    scrollAcc -= lines;
    if (lines != 0) PostWheelLines(lines * scrollDir);
}

- (void)scrollKeyUp:(BOOL)up {
    if (up) heldUp = NO; else heldDown = NO;
    if ((up && scrollDir == 1) || (!up && scrollDir == -1)) {
        BOOL otherHeld = up ? heldDown : heldUp;
        if (otherHeld) {
            scrollDir = up ? -1 : 1;
            [self stopScrollTimerOnly];
            scrollHeldTime = 0;
            scrollAcc = 0;
            [self startScrollTimer];
        } else {
            [self stopScrollAll];
        }
    }
}

- (void)stopScrollTimerOnly {
    [scrollDelayTimer invalidate];
    scrollDelayTimer = nil;
    [scrollTimer invalidate];
    scrollTimer = nil;
}

- (void)stopScrollAll {
    [self stopScrollTimerOnly];
    scrollDir = 0;
    scrollOwner = 0;
}

- (void)middleKeyDown:(int)owner {
    if (middleDown) return;
    middleDown = YES;
    middleOwner = owner;
    PostMouseButton(YES, 2, NO);
}

- (void)middleKeyUp:(int)owner {
    if (!middleDown) return;
    if (middleOwner != owner) return;
    middleDown = NO;
    middleOwner = 0;
    PostMouseButton(NO, 2, NO);
}

- (void)cleanupSet1 {
    if (scrollOwner == 1) {
        [self stopScrollAll];
        heldUp = NO;
        heldDown = NO;
    }
    if (middleDown && middleOwner == 1) {
        middleDown = NO;
        middleOwner = 0;
        PostMouseButton(NO, 2, NO);
    }
}

- (void)cleanupAll {
    [self stopScrollAll];
    heldUp = NO;
    heldDown = NO;
    if (middleDown) {
        middleDown = NO;
        middleOwner = 0;
        PostMouseButton(NO, 2, NO);
    }
    modActive = NO;
    modPhysDown = NO;
    PostEngineStateChanged();
}

@end

static CGEventRef MkbTapCallback(CGEventTapProxy proxy, CGEventType type, CGEventRef event, void *refcon) {
    Engine *e = (__bridge Engine *)refcon;
    return [e handleEvent:type event:event];
}

static void PostEngineStateChanged(void) {
    dispatch_async(dispatch_get_main_queue(), ^{
        [[NSNotificationCenter defaultCenter] postNotificationName:@"MKBEngineStateChanged" object:nil];
    });
}

// ==================== UDP 接收端 ====================

@interface RemoteManager : NSObject
@property (atomic) BOOL running;
@property (atomic) int port;
@property (atomic) BOOL connected;
@property (atomic) BOOL scanning;
@property (atomic, copy) NSString *clientName;
@property (atomic, copy) NSString *lastError;

+ (instancetype)shared;
- (void)startWithPort:(int)port;
- (void)stop;
- (void)startScan;
- (void)sendPhysicalPointerActivity;
- (NSString *)statusText;
- (NSArray *)devicesSnapshot;
@end

static const char kRemoteQueueKeyStorage;
static const void *kRemoteQueueKey = &kRemoteQueueKeyStorage;

@implementation RemoteManager {
    dispatch_queue_t q;
    int sock;
    dispatch_source_t readSrc;
    dispatch_source_t timerSrc;
    struct sockaddr_in clientAddr;
    char clientNameBuf[64];
    double lastRecv;
    BOOL leftDown;
    BOOL rightDown;
    BOOL middleDown;
    uint16_t btnSeqHist[16];
    double btnSeqTimes[16];
    int btnSeqIdx;
    uint16_t gestureSeqHist[16];
    double gestureSeqTimes[16];
    int gestureSeqIdx;
    uint16_t keySeqHist[16];
    double keySeqTimes[16];
    int keySeqIdx;
    double remX;
    double remY;
    double scanEnd;
    double lastDiscover;
    NSMutableArray *devices;
    // 系统状态采样（独立串行队列，IOKit/ps 等慢调用不阻塞触控板事件处理）
    dispatch_queue_t sysQ;
    BOOL sysSampling;          // 仅 q 访问
    NSUInteger sysSession;     // 仅 q 访问：连接/断开时递增，旧采样回传即丢弃
    NSUInteger sysGen;         // 仅 q 访问：统计基线重置代数
    NSUInteger sysLastGen;     // 仅 sysQ 访问
    BOOL havePrevCpu;          // 以下 CPU/磁盘基线仅在 sysQ 访问
    uint64_t prevCpuTotal;
    uint64_t prevCpuIdle;
    BOOL havePrevDiskIO;
    uint64_t prevDiskReadBytes;
    uint64_t prevDiskWriteBytes;
    double prevDiskIOTime;
    double lastSysInfoSent;    // 仅 q 访问
    // 进程列表采样（独立串行队列，不阻塞触控板事件处理）
    dispatch_queue_t procQ;
    dispatch_source_t procTimer;
    NSUInteger procSession;
    NSArray *procTop;
    // 硬件品牌型号（独立队列读取一次，不阻塞触控板事件）
    dispatch_queue_t hwQ;
    NSUInteger hwSession;
    NSString *hwCpuName;
    NSString *hwGpuName;
    NSString *hwMemName;
    NSString *hwDiskName;
    // 文本输入同步（T_TEXT / T_TEXT_ACK / T_KEY）
    dispatch_queue_t textQ;
    BOOL hasTextSession;        // q：是否已见过会话
    uint32_t textSession;       // q：当前会话 ID
    uint32_t textLastQueuedRevision; // q：当前会话已接受的最大修订号
    NSLock *textStateLock;      // 保护 textQ 的待处理操作队列
    uint32_t textEpoch;         // textStateLock：每次会话状态重置递增，旧 worker 见到变化立即退出
    NSMutableArray *textPendingOps; // textStateLock：按到达顺序保存文本快照与按键操作；连续文本快照合并
    BOOL textWorkerScheduled;      // textStateLock
    uint32_t rxTextSession;     // q：分片重组状态
    uint32_t rxTextRevision;
    uint16_t rxTextChunkCount;
    uint32_t rxTextTotalBytes;
    NSMutableArray *rxTextChunks;
    uint32_t textAppliedSession; // 仅 textQ：已镜像到目标输入焦点的会话
    NSString *textApplied;       // 仅 textQ：已镜像的文本基线
}

+ (instancetype)shared {
    static RemoteManager *inst = nil;
    static dispatch_once_t once;
    dispatch_once(&once, ^{ inst = [[RemoteManager alloc] init]; });
    return inst;
}

- (instancetype)init {
    if ((self = [super init])) {
        q = dispatch_queue_create("com.fanshuo.mousekeybridge.remote", DISPATCH_QUEUE_SERIAL);
        dispatch_queue_set_specific(q, kRemoteQueueKey, (void *)kRemoteQueueKey, NULL);
        sysQ = dispatch_queue_create("com.fanshuo.mousekeybridge.sysinfo", DISPATCH_QUEUE_SERIAL);
        procQ = dispatch_queue_create("com.fanshuo.mousekeybridge.procs", DISPATCH_QUEUE_SERIAL);
        procTop = @[];
        procSession = 0;
        hwQ = dispatch_queue_create("com.fanshuo.mousekeybridge.hwinfo", DISPATCH_QUEUE_SERIAL);
        hwSession = 0;
        hwCpuName = @"";
        hwGpuName = @"";
        hwMemName = @"";
        hwDiskName = @"";
        textQ = dispatch_queue_create("com.fanshuo.mousekeybridge.text", DISPATCH_QUEUE_SERIAL);
        hasTextSession = NO;
        textSession = 0;
        textLastQueuedRevision = 0;
        textStateLock = [[NSLock alloc] init];
        textEpoch = 0;
        textPendingOps = [NSMutableArray array];
        textWorkerScheduled = NO;
        rxTextSession = 0;
        rxTextRevision = 0;
        rxTextChunkCount = 0;
        rxTextTotalBytes = 0;
        rxTextChunks = nil;
        textAppliedSession = 0;
        textApplied = @"";
        sock = -1;
        self.port = kDefaultPort;
        self.running = NO;
        self.connected = NO;
        self.scanning = NO;
        sysSampling = NO;
        sysSession = 0;
        sysGen = 0;
        sysLastGen = 0;
        lastSysInfoSent = 0;
        memset(btnSeqHist, 0, sizeof(btnSeqHist));
        memset(btnSeqTimes, 0, sizeof(btnSeqTimes));
        memset(gestureSeqHist, 0, sizeof(gestureSeqHist));
        memset(gestureSeqTimes, 0, sizeof(gestureSeqTimes));
        memset(keySeqHist, 0, sizeof(keySeqHist));
        memset(keySeqTimes, 0, sizeof(keySeqTimes));
        btnSeqIdx = 0;
        gestureSeqIdx = 0;
        keySeqIdx = 0;
        devices = [NSMutableArray array];
        _clientName = @"";
        _lastError = @"";
    }
    return self;
}

- (BOOL)isOnQueue {
    return dispatch_get_specific(kRemoteQueueKey) == kRemoteQueueKey;
}

- (void)clearSeqHistory {
    memset(btnSeqHist, 0, sizeof(btnSeqHist));
    memset(btnSeqTimes, 0, sizeof(btnSeqTimes));
    memset(gestureSeqHist, 0, sizeof(gestureSeqHist));
    memset(gestureSeqTimes, 0, sizeof(gestureSeqTimes));
    memset(keySeqHist, 0, sizeof(keySeqHist));
    memset(keySeqTimes, 0, sizeof(keySeqTimes));
    btnSeqIdx = 0;
    gestureSeqIdx = 0;
    keySeqIdx = 0;
}

// 安卓端会把同一个 BTN/GESTURE 包连发 2~3 次；按短时间窗口 + 最近 16 个 seq 去重
- (BOOL)isDuplicateSeq:(uint16_t)seq hist:(uint16_t *)hist times:(double *)times idx:(int *)idxPtr {
    double now = CFAbsoluteTimeGetCurrent();
    for (int i = 0; i < 16; i++) {
        if (times[i] > 0 && now - times[i] <= 2.0 && hist[i] == seq) return YES;
    }
    int idx = *idxPtr;
    hist[idx] = seq;
    times[idx] = now;
    *idxPtr = (idx + 1) & 15;
    return NO;
}

- (void)notifyChangedOnMain {
    dispatch_async(dispatch_get_main_queue(), ^{
        [[NSNotificationCenter defaultCenter] postNotificationName:@"MKBRemoteChanged" object:nil];
    });
}

- (void)notifyScanFinishedOnMain {
    dispatch_async(dispatch_get_main_queue(), ^{
        [[NSNotificationCenter defaultCenter] postNotificationName:@"MKBScanFinished" object:nil];
        [[NSNotificationCenter defaultCenter] postNotificationName:@"MKBRemoteChanged" object:nil];
    });
}

- (void)startWithPort:(int)port {
    void (^blk)(void) = ^{
        [self doStopLocked];
        self.port = port;
        self.lastError = @"";
        int s = socket(AF_INET, SOCK_DGRAM, 0);
        if (s < 0) { self.lastError = @"创建 UDP 套接字失败"; [self notifyChangedOnMain]; return; }
        int yes = 1;
        setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof(yes));
        setsockopt(s, SOL_SOCKET, SO_BROADCAST, &yes, sizeof(yes));
        int fl = fcntl(s, F_GETFL, 0);
        fcntl(s, F_SETFL, fl | O_NONBLOCK);
        struct sockaddr_in addr;
        memset(&addr, 0, sizeof(addr));
        addr.sin_family = AF_INET;
        addr.sin_port = htons((uint16_t)port);
        addr.sin_addr.s_addr = htonl(INADDR_ANY);
        if (bind(s, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
            close(s);
            self.lastError = [NSString stringWithFormat:@"端口 %d 绑定失败（可能被占用）", port];
            [self notifyChangedOnMain];
            return;
        }
        sock = s;
        self.running = YES;
        readSrc = dispatch_source_create(DISPATCH_SOURCE_TYPE_READ, (uintptr_t)sock, 0, q);
        dispatch_source_set_event_handler(readSrc, ^{
            [self drainSocketLocked];
        });
        dispatch_resume(readSrc);

        timerSrc = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, q);
        dispatch_source_set_timer(timerSrc, dispatch_time(DISPATCH_TIME_NOW, 500 * NSEC_PER_MSEC), 500 * NSEC_PER_MSEC, 100 * NSEC_PER_MSEC);
        dispatch_source_set_event_handler(timerSrc, ^{
            [self timerTickLocked];
        });
        dispatch_resume(timerSrc);
        [self notifyChangedOnMain];
    };
    if ([self isOnQueue]) blk(); else dispatch_sync(q, blk);
}

- (void)stop {
    void (^blk)(void) = ^{
        [self doStopLocked];
        [self notifyChangedOnMain];
    };
    if ([self isOnQueue]) blk(); else dispatch_sync(q, blk);
}

- (void)doStopLocked {
    if (readSrc) { dispatch_source_cancel(readSrc); readSrc = nil; }
    if (timerSrc) { dispatch_source_cancel(timerSrc); timerSrc = nil; }
    [self stopProcSamplingLocked];
    [self stopHardwareInfoLocked];
    [self releaseAllButtonsLocked];
    if (sock >= 0) { close(sock); sock = -1; }
    self.running = NO;
    self.connected = NO;
    self.scanning = NO;
    lastRecv = 0;
    scanEnd = 0;
    lastDiscover = 0;
    clientNameBuf[0] = 0;
    self.clientName = @"";
    [self clearSeqHistory];
    [self resetSysStatsLocked];
    [self resetTextSessionStateLocked];
    [devices removeAllObjects];
}

- (void)resetTextRxLocked {
    rxTextSession = 0;
    rxTextRevision = 0;
    rxTextChunkCount = 0;
    rxTextTotalBytes = 0;
    rxTextChunks = nil;
}

// 仅 q 调用：丢弃当前会话/重组状态，并让 textQ 重置镜像基线（不删除目标应用里已经输入的文字）
- (void)resetTextSessionStateLocked {
    hasTextSession = NO;
    textSession = 0;
    textLastQueuedRevision = 0;
    [self resetTextRxLocked];
    [textStateLock lock];
    textEpoch++;
    if (textPendingOps) [textPendingOps removeAllObjects];
    textWorkerScheduled = NO; // 新操作会用新 epoch 另起 worker；旧 worker 退出时不改这个标志
    [textStateLock unlock];
    __weak RemoteManager *weakSelf = self;
    dispatch_async(textQ, ^{
        RemoteManager *strongSelf = weakSelf;
        if (!strongSelf) return;
        strongSelf->textAppliedSession = 0;
        strongSelf->textApplied = @"";
    });
}

// 仅 q 调用：按到达顺序追加文本操作（文本快照/按键），连续文本快照合并为最新但绝不跨按键合并。
- (void)enqueueTextOpLocked:(NSArray *)op coalesceSnapshot:(BOOL)coalesce {
    [textStateLock lock];
    if (!textPendingOps) textPendingOps = [NSMutableArray array];
    if (coalesce && textPendingOps.count > 0) {
        NSArray *last = [textPendingOps lastObject];
        if ([last isKindOfClass:[NSArray class]] && [last[0] intValue] == 0) {
            [textPendingOps removeLastObject];
        }
    }
    [textPendingOps addObject:op];
    BOOL needSchedule = !textWorkerScheduled;
    uint32_t epoch = textEpoch;
    if (needSchedule) textWorkerScheduled = YES;
    [textStateLock unlock];
    if (needSchedule) {
        __weak RemoteManager *weakSelf = self;
        dispatch_async(textQ, ^{
            RemoteManager *strongSelf = weakSelf;
            if (!strongSelf) return;
            [strongSelf textWorkerMainWithEpoch:epoch];
        });
    }
}

- (void)startScan {
    dispatch_async(q, ^{
        if (!self.running) { self.lastError = @"请先启用触控板接收"; [self notifyChangedOnMain]; return; }
        [devices removeAllObjects];
        self.scanning = YES;
        scanEnd = CFAbsoluteTimeGetCurrent() + 3.0;
        lastDiscover = 0;
        [self notifyChangedOnMain];
    });
}

- (NSString *)statusText {
    if (!self.running) {
        NSString *err = self.lastError;
        if (err.length > 0) return err;
        return @"未启用";
    }
    if (self.connected) {
        NSString *name = self.clientName;
        if (name.length == 0) name = @"Android";
        return [NSString stringWithFormat:@"已连接：%@", name];
    }
    return [NSString stringWithFormat:@"等待连接（UDP %d）", self.port];
}

- (NSArray *)devicesSnapshot {
    if ([self isOnQueue]) return [devices copy] ?: @[];
    __block NSArray *arr = nil;
    dispatch_sync(q, ^{
        arr = [self->devices copy];
    });
    return arr ?: @[];
}

- (void)drainSocketLocked {
    if (sock < 0) return;
    uint8_t buf[kRemoteRecvBufSize];
    for (int i = 0; i < 64; i++) {
        struct sockaddr_in from;
        socklen_t fl = sizeof(from);
        memset(&from, 0, sizeof(from));
        ssize_t n = recvfrom(sock, buf, sizeof(buf), 0, (struct sockaddr *)&from, &fl);
        if (n <= 0) break;
        [self processPacketLocked:buf len:(int)n from:&from];
    }
}

- (void)sendTypeLocked:(uint8_t)type seq:(uint16_t)seq token:(uint32_t)token payload:(const uint8_t *)payload plen:(int)plen to:(const struct sockaddr_in *)dst {
    if (sock < 0 || !dst) return;
    uint8_t buf[1024];
    if (plen < 0 || 12 + plen > (int)sizeof(buf)) return;
    BuildHeader(buf, type, seq, token);
    if (plen > 0 && payload) memcpy(buf + 12, payload, (size_t)plen);
    sendto(sock, buf, (size_t)(12 + plen), 0, (const struct sockaddr *)dst, sizeof(*dst));
}

- (void)sendAckLocked:(uint16_t)seq token:(uint32_t)token result:(uint8_t)result to:(const struct sockaddr_in *)dst {
    uint8_t p[1];
    p[0] = result;
    [self sendTypeLocked:kPktHelloAck seq:seq token:token payload:p plen:1 to:dst];
}

- (void)broadcastDiscoverLocked {
    if (sock < 0) return;
    struct sockaddr_in bc;
    memset(&bc, 0, sizeof(bc));
    bc.sin_family = AF_INET;
    bc.sin_port = htons((uint16_t)self.port);
    bc.sin_addr.s_addr = htonl(INADDR_BROADCAST);
    uint8_t buf[12];
    BuildHeader(buf, kPktDiscover, 0, 0);
    sendto(sock, buf, 12, 0, (struct sockaddr *)&bc, sizeof(bc));
}

- (void)sendAnnounceLocked:(const struct sockaddr_in *)dst {
    const char *name = "MouseKeyBridge Mac";
    [self sendTypeLocked:kPktAnnounce seq:0 token:0 payload:(const uint8_t *)name plen:(int)strlen(name) to:dst];
}

- (void)sendPhysicalPointerActivity {
    dispatch_async(q, ^{
        if (!self.running || !self.connected || sock < 0) return;
        struct sockaddr_in dst = clientAddr;
        [self sendTypeLocked:kPktPhysPointer seq:0 token:0 payload:NULL plen:0 to:&dst];
    });
}

- (void)processPacketLocked:(const uint8_t *)buf len:(int)len from:(const struct sockaddr_in *)from {
    if (len < 12) return;
    if (buf[0] != 'M' || buf[1] != 'K' || buf[2] != 'B' || buf[3] != '1') return;
    if (buf[4] != 1) return;
    uint8_t type = buf[5];
    uint16_t seq = Rd16(buf + 6);

    if (type == kPktDiscover) {
        if (len == 12) [self sendAnnounceLocked:from];
        return;
    }
    if (type == kPktAnnounce) {
        if (self.scanning && len > 12) {
            int nlen = len - 12;
            if (nlen > 48) nlen = 48;
            NSString *name = [[NSString alloc] initWithBytes:buf + 12 length:(NSUInteger)nlen encoding:NSUTF8StringEncoding];
            char ipbuf[INET_ADDRSTRLEN];
            memset(ipbuf, 0, sizeof(ipbuf));
            inet_ntop(AF_INET, &from->sin_addr, ipbuf, sizeof(ipbuf));
            NSString *ip = [NSString stringWithUTF8String:ipbuf];
            if (name.length > 0 && ip.length > 0) {
                BOOL exists = NO;
                for (NSDictionary *d in devices) {
                    if ([d[@"ip"] isEqualToString:ip] && [d[@"name"] isEqualToString:name]) { exists = YES; break; }
                }
                if (!exists) {
                    [devices addObject:@{@"name": name, @"ip": ip}];
                    [self notifyChangedOnMain];
                }
            }
        }
        return;
    }
    if (type == kPktHello) {
        double now = CFAbsoluteTimeGetCurrent();
        BOOL sameClient = self.connected
                && from->sin_addr.s_addr == clientAddr.sin_addr.s_addr
                && from->sin_port == clientAddr.sin_port
                && (now - lastRecv) < 1.0;
        if (sameClient) {
            // 安卓端在收到 HELLO_ACK 前会重复发 HELLO：同客户端视为幂等刷新，不重启采样/不释放按键
            lastRecv = now;
            [self sendAckLocked:seq token:0 result:0 to:from];
            return;
        }
        if (self.connected) [self releaseAllButtonsLocked];
        [self resetSysStatsLocked];
        [self resetTextSessionStateLocked];
        clientAddr = *from;
        self.connected = YES;
        self.lastError = @"";
        lastRecv = now;
        remX = 0;
        remY = 0;
        int nlen = len - 12;
        if (nlen < 0) nlen = 0;
        if (nlen > 63) nlen = 63;
        if (nlen > 0) memcpy(clientNameBuf, buf + 12, (size_t)nlen);
        clientNameBuf[nlen] = 0;
        if (clientNameBuf[0] == 0) strcpy(clientNameBuf, "Android");
        self.clientName = [NSString stringWithUTF8String:clientNameBuf] ?: @"Android";
        [self clearSeqHistory];
        [self sendAckLocked:seq token:0 result:0 to:from];
        [self startProcSamplingLocked];
        [self startHardwareInfoLocked];
        lastSysInfoSent = now;
        [self scheduleSysInfoLocked:&clientAddr];
        [self notifyChangedOnMain];
        return;
    }
    if (!self.running || !self.connected) return;
    if (from->sin_addr.s_addr != clientAddr.sin_addr.s_addr || from->sin_port != clientAddr.sin_port) return;
    lastRecv = CFAbsoluteTimeGetCurrent();

    switch (type) {
        case kPktMove: {
            if (len < 16) return;
            int dx = (int)(int16_t)Rd16(buf + 12);
            int dy = (int)(int16_t)Rd16(buf + 14);
            double speed = (double)gConfig.remoteSpeed;
            remX += dx * speed;
            remY += dy * speed;
            int ix = (int)(remX >= 0 ? floor(remX) : ceil(remX));
            int iy = (int)(remY >= 0 ? floor(remY) : ceil(remY));
            remX -= ix;
            remY -= iy;
            if (ix != 0 || iy != 0) [self postMoveLocked:ix dy:iy];
            break;
        }
        case kPktBtn: {
            if (len < 14) return;
            int button = buf[12];
            BOOL down = buf[13] != 0;
            if ([self isDuplicateSeq:seq hist:btnSeqHist times:btnSeqTimes idx:&btnSeqIdx]) return;
            if (button == 0) { leftDown = down; PostMouseButton(down, 0, YES); }
            else if (button == 1) { rightDown = down; PostMouseButton(down, 1, YES); }
            else if (button == 2) { middleDown = down; PostMouseButton(down, 2, YES); }
            break;
        }
        case kPktScroll: {
            if (len < 13) return;
            int8_t d = (int8_t)buf[12];
            if (d != 0) PostWheelLines((int)d);
            break;
        }
        case kPktHeartbeat: {
            [self sendTypeLocked:kPktHeartbeat seq:0 token:0 payload:NULL plen:0 to:from];
            break;
        }
        case kPktGesture: {
            if (len < 13) return;
            int gid = (int)(buf[12] & 0xff);
            if ([self isDuplicateSeq:seq hist:gestureSeqHist times:gestureSeqTimes idx:&gestureSeqIdx]) return;
            PostMacGesture(gid);
            break;
        }
        case kPktText: {
            [self handleTextPacketLocked:buf len:len from:from];
            break;
        }
        case kPktKey: {
            if (len < 13) return;
            int keyCode = (int)(buf[12] & 0xff);
            if (keyCode != kKeyBackspace && keyCode != kKeyReturn) return;
            if ([self isDuplicateSeq:seq hist:keySeqHist times:keySeqTimes idx:&keySeqIdx]) return;
            // 与文本快照进入同一条有序队列，避免“先输入再删除/回车”被乱序执行
            [self enqueueTextOpLocked:@[@1, @(keyCode)] coalesceSnapshot:NO];
            break;
        }
        default:
            break;
    }
}

- (void)sendTextAckLocked:(uint32_t)sessionId revision:(uint32_t)revision to:(const struct sockaddr_in *)dst {
    uint8_t p[8];
    Wr32(p, sessionId);
    Wr32(p + 4, revision);
    [self sendTypeLocked:kPktTextAck seq:0 token:0 payload:p plen:8 to:dst];
}

// 仅 q 调用：T_TEXT 分片重组；收齐并解出 UTF-8 后回 T_TEXT_ACK，再把最新修订交给 textQ。
// 旧会话/过时修订的延迟包只回 ACK，不注入。
- (void)handleTextPacketLocked:(const uint8_t *)buf len:(int)len from:(const struct sockaddr_in *)from {
    if (len < 12 + 18) return;
    const uint8_t *p = buf + 12;
    int plen = len - 12;
    uint8_t ver = p[0];
    uint8_t flags = p[1];
    uint16_t chunkIndex = Rd16(p + 2);
    uint16_t chunkCount = Rd16(p + 4);
    uint32_t sid = Rd32(p + 6);
    uint32_t rev = Rd32(p + 10);
    uint32_t total = Rd32(p + 14);
    if (ver != 1 || flags != 0) return;
    if (chunkCount < 1 || chunkCount > (uint16_t)kTextMaxChunks || chunkIndex >= chunkCount) return;
    if (total > (uint32_t)kTextMaxBytes) return;
    int chunkLen = plen - 18;
    if (chunkLen < 0 || chunkLen > kTextChunkMax) return;
    if (total == 0) {
        if (chunkLen != 0) return;
    } else if ((uint32_t)chunkLen > total) {
        return;
    }

    BOOL sameRx = (rxTextChunks != nil && rxTextSession == sid && rxTextRevision == rev
                   && rxTextChunkCount == chunkCount && rxTextTotalBytes == total);
    if (!sameRx) {
        rxTextSession = sid;
        rxTextRevision = rev;
        rxTextChunkCount = chunkCount;
        rxTextTotalBytes = total;
        rxTextChunks = [NSMutableArray arrayWithCapacity:chunkCount];
        for (uint16_t i = 0; i < chunkCount; i++) [rxTextChunks addObject:[NSNull null]];
    }
    rxTextChunks[chunkIndex] = [NSData dataWithBytes:(p + 18) length:(NSUInteger)chunkLen];

    for (uint16_t i = 0; i < rxTextChunkCount; i++) {
        if (![rxTextChunks[i] isKindOfClass:[NSData class]]) return; // 仍有分片未到
    }
    NSMutableData *all = [NSMutableData dataWithCapacity:(NSUInteger)rxTextTotalBytes];
    for (uint16_t i = 0; i < rxTextChunkCount; i++) {
        id obj = rxTextChunks[i];
        if (![obj isKindOfClass:[NSData class]]) return;
        [all appendData:(NSData *)obj];
    }
    if (all.length != (NSUInteger)rxTextTotalBytes) {
        [self resetTextRxLocked];
        return;
    }
    NSString *snapshot = nil;
    if (all.length == 0) {
        snapshot = @"";
    } else {
        snapshot = [[NSString alloc] initWithData:all encoding:NSUTF8StringEncoding];
    }
    if (!snapshot) {
        [self resetTextRxLocked];
        return;
    }
    uint32_t ackSid = rxTextSession;
    uint32_t ackRev = rxTextRevision;
    [self resetTextRxLocked];

    BOOL acceptedSession = NO;
    if (!hasTextSession) {
        hasTextSession = YES;
        textSession = ackSid;
        textLastQueuedRevision = 0;
        acceptedSession = YES;
    } else if (ackSid == textSession) {
        acceptedSession = YES;
    } else if ((int32_t)(ackSid - textSession) > 0) {
        textSession = ackSid;
        textLastQueuedRevision = 0;
        acceptedSession = YES;
    }
    [self sendTextAckLocked:ackSid revision:ackRev to:from];
    if (!acceptedSession) return; // 旧会话延迟到达：只回 ACK
    if (ackRev <= textLastQueuedRevision) return; // 重复/过时修订
    textLastQueuedRevision = ackRev;

    [self enqueueTextOpLocked:@[@0, [snapshot copy], @(ackSid)] coalesceSnapshot:YES];
}

// 仅 textQ 串行调用：按队列顺序处理文本快照与按键；注入期间连续的文本快照已在入队时合并，
// 中间快照被跳过，避免语音识别连续改写时注入队列积压，同时保持与按键的先后顺序。
- (void)textWorkerMainWithEpoch:(uint32_t)myEpoch {
    while (YES) {
        NSArray *op = nil;
        [textStateLock lock];
        if (textEpoch != myEpoch) {
            // 会话状态已重置：操作队列/workerScheduled 已由重置方处理，旧 worker 直接退出
            [textStateLock unlock];
            return;
        }
        if (!textPendingOps || textPendingOps.count == 0) {
            textWorkerScheduled = NO;
            [textStateLock unlock];
            return;
        }
        op = [textPendingOps objectAtIndex:0];
        [textPendingOps removeObjectAtIndex:0];
        [textStateLock unlock];
        @autoreleasepool {
            if (op.count >= 2 && [op[0] intValue] == 0) {
                uint32_t sid = op.count >= 3 ? [op[2] unsignedIntValue] : 0;
                [self applyTextSnapshot:op[1] session:sid];
            } else if (op.count >= 2) {
                [self applyRemoteKey:[op[1] intValue]];
            }
        }
    }
}

// 仅 textQ 串行调用：执行安卓端键盘映射来的删除/回车按键。
- (void)applyRemoteKey:(int)keyCode {
    if (keyCode == kKeyBackspace) {
        PostBackspaceKey();
    } else if (keyCode == kKeyReturn) {
        PostReturnKey();
        // 回车后目标输入框可能换行、发送或清空；镜像基线归零，与安卓端清空输入框后的新一段同步对齐
        textApplied = @"";
    }
}

// 仅 textQ 调用：把目标应用当前焦点处的已镜像文本更新为 snapshot。
// 新旧文本按最长公共前缀求差异：旧尾部按组合字符数退格，再输入新尾部。
- (void)applyTextSnapshot:(NSString *)snapshot session:(uint32_t)session {
    if (session != textAppliedSession) {
        // 新会话：基线归零，但不清空目标应用里上一会话已经输入的文字
        textAppliedSession = session;
        textApplied = @"";
    }
    NSString *old = textApplied ?: @"";
    NSString *neu = snapshot ?: @"";
    if ([old isEqualToString:neu]) {
        textApplied = [neu copy];
        return;
    }
    NSUInteger oldLen = old.length;
    NSUInteger newLen = neu.length;
    NSUInteger prefix = 0;
    while (prefix < oldLen && prefix < newLen) {
        if ([old characterAtIndex:prefix] != [neu characterAtIndex:prefix]) break;
        prefix++;
    }
    // 前缀不能切开组合字符序列（含 emoji 代理对和组合音标），两字符串都回退到组合边界
    while (prefix > 0) {
        BOOL adjusted = NO;
        if (prefix < oldLen) {
            NSRange r = [old rangeOfComposedCharacterSequenceAtIndex:prefix - 1];
            if (NSMaxRange(r) > prefix) { prefix = r.location; adjusted = YES; }
        }
        if (adjusted) continue;
        if (prefix < newLen) {
            NSRange r = [neu rangeOfComposedCharacterSequenceAtIndex:prefix - 1];
            if (NSMaxRange(r) > prefix) { prefix = r.location; adjusted = YES; }
        }
        if (!adjusted) break;
    }
    // 旧尾部按用户感知字符逐个退格
    NSUInteger delCount = 0;
    NSUInteger pos = prefix;
    while (pos < oldLen) {
        NSRange r = [old rangeOfComposedCharacterSequenceAtIndex:pos];
        NSUInteger next = NSMaxRange(r);
        if (next <= pos) break;
        pos = next;
        delCount++;
    }
    for (NSUInteger i = 0; i < delCount; i++) PostBackspaceKey();
    // 新尾部按组合字符序列打包，每片最多 20 个 UTF-16 单元
    pos = prefix;
    while (pos < newLen) {
        NSUInteger start = pos;
        NSUInteger units = 0;
        while (pos < newLen) {
            NSRange r = [neu rangeOfComposedCharacterSequenceAtIndex:pos];
            NSUInteger next = NSMaxRange(r);
            if (next <= pos) next = pos + 1;
            if (next > newLen) next = newLen;
            NSUInteger seqUnits = next - pos;
            if (units > 0 && units + seqUnits > 20) break;
            if (seqUnits > 20) {
                NSUInteger take = 20;
                if (take > 1 && pos + take - 1 < newLen
                    && CFStringIsSurrogateHighCharacter([neu characterAtIndex:pos + take - 1])) {
                    take--;
                }
                if (take == 0) take = 1;
                pos += take;
                if (pos > newLen) pos = newLen;
                break;
            }
            units += seqUnits;
            pos = next;
            if (units >= 20) break;
        }
        if (pos <= start) pos = start + 1;
        PostUnicodeChunk(neu, NSMakeRange(start, pos - start));
    }
    textApplied = [neu copy];
}

- (void)resetSysStatsLocked {
    sysGen++;
    sysSession++;
    sysSampling = NO;
    lastSysInfoSent = 0;
    // CPU/磁盘基线由 sysQ 在发现 gen 变化时重置，避免跨线程写同一批字段
}

- (void)stopProcSamplingLocked {
    procSession++;
    procTop = @[];
    if (procTimer) {
        dispatch_source_cancel(procTimer);
        procTimer = nil;
    }
}

// 读取前 5 个进程（同名进程合并 CPU/内存，按 CPU 降序）；使用系统自带 ps 获取全量进程，无需 root/Helper。
- (NSArray *)readTopProcesses {
    NSData *data = RunCommandWithTimeout(@"/bin/ps", @[@"-ax", @"-ww", @"-o", @"pcpu,rss,comm", @"-r"], 2.0);
    if (data.length == 0) return nil;
    const uint8_t *bytes = (const uint8_t *)data.bytes;
    NSUInteger len = data.length;
    NSMutableDictionary *agg = [NSMutableDictionary dictionary];
    NSUInteger pos = 0;
    while (pos < len) {
        NSUInteger lineEnd = pos;
        while (lineEnd < len && bytes[lineEnd] != '\n') lineEnd++;
        NSUInteger lineLimit = lineEnd;
        if (lineLimit > pos && bytes[lineLimit - 1] == '\r') lineLimit--;
        NSUInteger p = pos;
        pos = (lineEnd < len) ? lineEnd + 1 : len;
        while (p < lineLimit && (bytes[p] == ' ' || bytes[p] == '\t')) p++;
        if (p >= lineLimit) continue;

        // %CPU（可为负数，如 ps 在测量窗口异常时）
        BOOL negative = NO;
        if (bytes[p] == '-') { negative = YES; p++; }
        else if (bytes[p] == '+') p++;
        BOOL gotDigit = NO;
        double cpu = 0;
        while (p < lineLimit && bytes[p] >= '0' && bytes[p] <= '9') {
            cpu = cpu * 10.0 + (double)(bytes[p] - '0');
            p++;
            gotDigit = YES;
        }
        if (p < lineLimit && bytes[p] == '.') {
            p++;
            double scale = 0.1;
            while (p < lineLimit && bytes[p] >= '0' && bytes[p] <= '9') {
                cpu += (double)(bytes[p] - '0') * scale;
                scale *= 0.1;
                p++;
                gotDigit = YES;
            }
        }
        if (!gotDigit) continue;
        if (p < lineLimit && bytes[p] != ' ' && bytes[p] != '\t') continue;
        if (negative) cpu = -cpu;
        while (p < lineLimit && (bytes[p] == ' ' || bytes[p] == '\t')) p++;
        if (p >= lineLimit) continue;

        // RSS（KB）
        unsigned long long rssKB = 0;
        BOOL gotRss = NO;
        while (p < lineLimit && bytes[p] >= '0' && bytes[p] <= '9') {
            rssKB = rssKB * 10ULL + (unsigned long long)(bytes[p] - '0');
            p++;
            gotRss = YES;
        }
        if (!gotRss) continue;
        if (p < lineLimit && bytes[p] != ' ' && bytes[p] != '\t') continue;
        while (p < lineLimit && (bytes[p] == ' ' || bytes[p] == '\t')) p++;
        if (p >= lineLimit) continue;

        // 可执行路径：去掉行尾空白，取最后一个 '/' 之后的进程名
        NSUInteger nameEnd = lineLimit;
        while (nameEnd > p && (bytes[nameEnd - 1] == ' ' || bytes[nameEnd - 1] == '\t')) nameEnd--;
        if (nameEnd <= p) continue;
        NSUInteger nameStart = p;
        for (NSUInteger k = p; k < nameEnd; k++) {
            if (bytes[k] == '/') nameStart = k + 1;
        }
        if (nameStart >= nameEnd) continue;
        NSString *name = [[NSString alloc] initWithBytes:(bytes + nameStart)
                                                  length:(nameEnd - nameStart)
                                                encoding:NSUTF8StringEncoding];
        if (name.length == 0) continue;
        if (cpu < 0) cpu = 0;
        NSMutableDictionary *entry = agg[name];
        if (!entry) {
            entry = [NSMutableDictionary dictionary];
            entry[@"name"] = name;
            entry[@"cpu"] = @0.0;
            entry[@"rssKB"] = @0ULL;
            agg[name] = entry;
        }
        entry[@"cpu"] = @([entry[@"cpu"] doubleValue] + cpu);
        entry[@"rssKB"] = @([entry[@"rssKB"] unsignedLongLongValue] + rssKB);
    }
    if (agg.count == 0) return nil;
    NSArray *all = [agg.allValues sortedArrayUsingComparator:^NSComparisonResult(id a, id b) {
        NSDictionary *da = (NSDictionary *)a, *db = (NSDictionary *)b;
        double ca = [da[@"cpu"] doubleValue], cb = [db[@"cpu"] doubleValue];
        if (ca > cb) return NSOrderedAscending;
        if (ca < cb) return NSOrderedDescending;
        unsigned long long ma = [da[@"rssKB"] unsignedLongLongValue], mb = [db[@"rssKB"] unsignedLongLongValue];
        if (ma > mb) return NSOrderedAscending;
        if (ma < mb) return NSOrderedDescending;
        return NSOrderedSame;
    }];
    NSUInteger n = MIN((NSUInteger)5, all.count);
    NSMutableArray *top = [NSMutableArray arrayWithCapacity:n];
    for (NSUInteger i = 0; i < n; i++) {
        NSDictionary *e = all[i];
        double cpu = [e[@"cpu"] doubleValue];
        if (cpu < 0) cpu = 0;
        if (cpu > 999.9) cpu = 999.9;
        unsigned long long rssKB = [e[@"rssKB"] unsignedLongLongValue];
        uint64_t memMB = (rssKB + 1023ULL) / 1024ULL;
        [top addObject:@{
            @"name": e[@"name"] ?: @"?",
            @"cpu": @(cpu),
            @"memMB": @(ClampU32(memMB))
        }];
    }
    return top;
}

- (void)startProcSamplingLocked {
    [self stopProcSamplingLocked];
    NSUInteger session = procSession;
    dispatch_source_t timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, procQ);
    if (!timer) return;
    dispatch_source_set_timer(timer, dispatch_time(DISPATCH_TIME_NOW, 0),
                              (uint64_t)(1.0 * NSEC_PER_SEC), (uint64_t)(0.1 * NSEC_PER_SEC));
    __weak RemoteManager *weakSelf = self;
    dispatch_source_set_event_handler(timer, ^{
        RemoteManager *strongSelf = weakSelf;
        if (!strongSelf) return;
        NSArray *top = [strongSelf readTopProcesses];
        if (!top) return;
        dispatch_async(strongSelf->q, ^{
            if (strongSelf->procSession != session) return;
            strongSelf->procTop = top;
        });
    });
    procTimer = timer;
    dispatch_resume(timer);
}

- (void)stopHardwareInfoLocked {
    hwSession++;
    hwCpuName = @"";
    hwGpuName = @"";
    hwMemName = @"";
    hwDiskName = @"";
}

- (void)startHardwareInfoLocked {
    [self stopHardwareInfoLocked];
    NSUInteger session = hwSession;
    __weak RemoteManager *weakSelf = self;
    dispatch_async(hwQ, ^{
        RemoteManager *strongSelf = weakSelf;
        if (!strongSelf) return;
        NSString *cpu = CPUBrandModel();
        NSString *gpu = ReadGPUModel();
        NSString *disk = ReadRootDiskModel();
        NSString *mem = ReadMemoryModuleModel();
        dispatch_async(strongSelf->q, ^{
            if (strongSelf->hwSession != session) return;
            strongSelf->hwCpuName = cpu ?: @"";
            strongSelf->hwGpuName = gpu ?: @"";
            strongSelf->hwMemName = mem ?: @"";
            strongSelf->hwDiskName = disk ?: @"";
        });
    });
}

- (void)scheduleSysInfoLocked:(const struct sockaddr_in *)dst {
    if (sysSampling || !self.connected || sock < 0 || !dst) return;
    sysSampling = YES;
    NSUInteger session = sysSession;
    NSUInteger gen = sysGen;
    struct sockaddr_in dstCopy = *dst;
    NSArray *procSnapshot = [procTop copy] ?: @[];
    NSString *cpuNameSnap = [hwCpuName copy] ?: @"";
    NSString *gpuNameSnap = [hwGpuName copy] ?: @"";
    NSString *memNameSnap = [hwMemName copy] ?: @"";
    NSString *diskNameSnap = [hwDiskName copy] ?: @"";
    __weak RemoteManager *weakSelf = self;
    dispatch_async(sysQ, ^{
        RemoteManager *strongSelf = weakSelf;
        if (!strongSelf) return;
        [strongSelf computeAndSendSysInfo:procSnapshot
                                   cpuName:cpuNameSnap
                                   gpuName:gpuNameSnap
                                   memName:memNameSnap
                                  diskName:diskNameSnap
                                       dst:dstCopy
                                   session:session
                                       gen:gen];
    });
}

// 只在独立 sysQ 上执行：IOKit 枚举/statfs/ps 解析等慢操作不占用触控板事件队列
- (void)computeAndSendSysInfo:(NSArray *)procSnapshot
                      cpuName:(NSString *)cpuNameSnap
                      gpuName:(NSString *)gpuNameSnap
                      memName:(NSString *)memNameSnap
                     diskName:(NSString *)diskNameSnap
                          dst:(struct sockaddr_in)dstCopy
                      session:(NSUInteger)session
                          gen:(NSUInteger)gen {
    if (gen != sysLastGen) {
        sysLastGen = gen;
        havePrevCpu = NO;
        prevCpuTotal = 0;
        prevCpuIdle = 0;
        havePrevDiskIO = NO;
        prevDiskReadBytes = 0;
        prevDiskWriteBytes = 0;
        prevDiskIOTime = 0;
    }

    double now = CFAbsoluteTimeGetCurrent();
    mach_port_t host = mach_host_self();

    // CPU：两次 host_statistics 的 tick 差值
    double cpuPct = 0;
    host_cpu_load_info_data_t cpuInfo;
    mach_msg_type_number_t cpuCount = HOST_CPU_LOAD_INFO_COUNT;
    if (host_statistics(host, HOST_CPU_LOAD_INFO, (host_info_t)&cpuInfo, &cpuCount) == KERN_SUCCESS) {
        uint64_t user = (uint64_t)cpuInfo.cpu_ticks[CPU_STATE_USER];
        uint64_t sys = (uint64_t)cpuInfo.cpu_ticks[CPU_STATE_SYSTEM];
        uint64_t nice = (uint64_t)cpuInfo.cpu_ticks[CPU_STATE_NICE];
        uint64_t idle = (uint64_t)cpuInfo.cpu_ticks[CPU_STATE_IDLE];
        uint64_t total = user + sys + nice + idle;
        if (havePrevCpu && total > prevCpuTotal && idle >= prevCpuIdle) {
            uint64_t dt = total - prevCpuTotal;
            uint64_t di = idle - prevCpuIdle;
            if (di > dt) di = dt;
            cpuPct = 100.0 * (double)(dt - di) / (double)dt;
        }
        prevCpuTotal = total;
        prevCpuIdle = idle;
        havePrevCpu = YES;
    }
    if (cpuPct < 0) cpuPct = 0;
    if (cpuPct > 100) cpuPct = 100;

    // 内存
    uint64_t memTotalBytes = 0;
    size_t memSize = sizeof(memTotalBytes);
    if (sysctlbyname("hw.memsize", &memTotalBytes, &memSize, NULL, 0) != 0) memTotalBytes = 0;
    uint64_t memUsedBytes = 0;
    uint64_t compressedBytes = 0;
    vm_statistics64_data_t vm;
    mach_msg_type_number_t vmCount = HOST_VM_INFO64_COUNT;
    if (host_statistics64(host, HOST_VM_INFO64, (host_info64_t)&vm, &vmCount) == KERN_SUCCESS) {
        vm_size_t pageSize = 0;
        if (host_page_size(host, &pageSize) == KERN_SUCCESS && pageSize > 0) {
            uint64_t pages = (uint64_t)vm.active_count + (uint64_t)vm.wire_count
                    + (uint64_t)vm.compressor_page_count;
            memUsedBytes = pages * (uint64_t)pageSize;
            compressedBytes = (uint64_t)vm.compressor_page_count * (uint64_t)pageSize;
        }
    }
    if (memTotalBytes > 0 && memUsedBytes > memTotalBytes) memUsedBytes = memTotalBytes;

    // 磁盘（根卷）
    uint64_t diskTotalBytes = 0, diskUsedBytes = 0;
    struct statfs st;
    if (statfs("/", &st) == 0) {
        uint64_t bsize = (uint64_t)st.f_bsize;
        diskTotalBytes = (uint64_t)st.f_blocks * bsize;
        uint64_t avail = (uint64_t)st.f_bavail * bsize;
        diskUsedBytes = diskTotalBytes > avail ? diskTotalBytes - avail : 0;
    }

    // 交换空间
    uint64_t swapUsedBytes = 0, swapTotalBytes = 0;
    ReadSwapUsage(&swapUsedBytes, &swapTotalBytes);

    // 磁盘读写（IOKit IOBlockStorageDriver 累计字节计数，换算成每秒速率）
    uint64_t diskReadBytes = 0, diskWriteBytes = 0;
    ReadDiskIOBytes(&diskReadBytes, &diskWriteBytes);
    double diskReadKBps = 0, diskWriteKBps = 0;
    if (havePrevDiskIO && prevDiskIOTime > 0) {
        double ioDt = now - prevDiskIOTime;
        if (ioDt > 0.05) {
            if (diskReadBytes >= prevDiskReadBytes)
                diskReadKBps = (double)(diskReadBytes - prevDiskReadBytes) / 1024.0 / ioDt;
            if (diskWriteBytes >= prevDiskWriteBytes)
                diskWriteKBps = (double)(diskWriteBytes - prevDiskWriteBytes) / 1024.0 / ioDt;
        }
    }
    prevDiskReadBytes = diskReadBytes;
    prevDiskWriteBytes = diskWriteBytes;
    prevDiskIOTime = now;
    havePrevDiskIO = YES;
    if (diskReadKBps < 0) diskReadKBps = 0;
    if (diskWriteKBps < 0) diskWriteKBps = 0;

    // 负载
    double loads[3] = {0, 0, 0};
    double load1 = 0;
    if (getloadavg(loads, 3) > 0) load1 = loads[0];
    if (load1 < 0) load1 = 0;

    int cores = (int)[[NSProcessInfo processInfo] activeProcessorCount];
    if (cores < 0) cores = 0;
    if (cores > 255) cores = 255;

    double uptime = [[NSProcessInfo processInfo] systemUptime];
    if (uptime < 0) uptime = 0;
    uint32_t uptimeSec = ClampU32((uint64_t)uptime);

    uint8_t memPressure = ReadMemoryPressureLevel();

    double gpuUtilPct = -1.0;
    uint64_t gpuVramUsedBytes = 0, gpuVramTotalBytes = 0;
    ReadGPUInfo(&gpuUtilPct, &gpuVramUsedBytes, &gpuVramTotalBytes);
    uint32_t gpuUtilX10 = 0xFFFFFFFFu;
    if (gpuUtilPct >= 0) {
        double gp = gpuUtilPct;
        if (gp < 0) gp = 0;
        if (gp > 100) gp = 100;
        gpuUtilX10 = ClampU32((uint64_t)llround(gp * 10.0));
    }

    // 固定 552 字节：24 基础 + 64 盘名 + 72 ext1 + 12 ext2 + 16 ext3 + 168 ext4 + 196 ext5(硬件品牌型号)
    uint8_t p[552];
    memset(p, 0, sizeof(p));
    p[0] = 2; // 协议版本 2
    p[1] = (uint8_t)cores;
    uint32_t cpuX10 = (uint32_t)llround(cpuPct * 10.0);
    if (cpuX10 > 1000) cpuX10 = 1000;
    Wr16(p + 2, (uint16_t)cpuX10);
    Wr32(p + 4, ClampU32(memUsedBytes >> 20));
    Wr32(p + 8, ClampU32(memTotalBytes >> 20));
    Wr32(p + 12, ClampU32(diskUsedBytes >> 20));
    Wr32(p + 16, ClampU32(diskTotalBytes >> 20));
    Wr32(p + 20, ClampU32((uint64_t)llround(load1 * 100.0)));
    // 系统盘卷名固定 64 字节区（offset 24–87，结尾 NUL）
    WriteUTF8Fixed(RootVolumeDisplayName(), p + 24, 63);
    // ext1 offset 88 起：交换空间、磁盘读写、运行时间、主机名
    Wr32(p + 88, 1);
    Wr32(p + 92, ClampU32(swapUsedBytes >> 20));
    Wr32(p + 96, ClampU32(swapTotalBytes >> 20));
    Wr32(p + 100, ClampU32((uint64_t)llround(diskReadKBps)));
    Wr32(p + 104, ClampU32((uint64_t)llround(diskWriteKBps)));
    Wr32(p + 108, uptimeSec);
    WriteUTF8Fixed(HostDisplayName(), p + 112, 47);
    // ext2 offset 160 起：压缩内存 MB、内存压力等级(1正常/2警告/4严重)
    Wr32(p + 160, 1);
    Wr32(p + 164, ClampU32(compressedBytes >> 20));
    p[168] = memPressure;
    // ext3 offset 172 起：GPU 利用率 x10（0xFFFFFFFF=不可用）、显存已用 MB、显存总量 MB
    Wr32(p + 172, 1);
    Wr32(p + 176, gpuUtilX10);
    Wr32(p + 180, ClampU32(gpuVramUsedBytes >> 20));
    Wr32(p + 184, ClampU32(gpuVramTotalBytes >> 20));
    // ext4 offset 188 起：进程列表（版本、数量、保留、5 × 32 字节：名称 24 + CPU x10 4 + 内存 MB 4）
    Wr32(p + 188, 1);
    int procCount = procSnapshot ? (int)MIN((NSUInteger)5, procSnapshot.count) : 0;
    p[192] = (uint8_t)procCount;
    for (int i = 0; i < procCount; i++) {
        NSDictionary *e = procSnapshot[(NSUInteger)i];
        uint8_t *dst = p + 196 + i * 32;
        NSString *name = e[@"name"];
        if (![name isKindOfClass:[NSString class]] || name.length == 0) name = @"?";
        WriteUTF8Fixed(name, dst, 23);
        double pc = [e[@"cpu"] doubleValue];
        if (pc < 0) pc = 0;
        if (pc > 999.9) pc = 999.9;
        Wr32(dst + 24, ClampU32((uint64_t)llround(pc * 10.0)));
        Wr32(dst + 28, ClampU32([e[@"memMB"] unsignedLongLongValue]));
    }
    // ext5 offset 356 起：CPU/GPU/内存/磁盘品牌+型号（各 48 字节 UTF-8，空串表示未读到）
    Wr32(p + 356, 1);
    WriteUTF8Fixed(cpuNameSnap ?: @"", p + 360, 47);
    WriteUTF8Fixed(gpuNameSnap ?: @"", p + 408, 47);
    WriteUTF8Fixed(memNameSnap ?: @"", p + 456, 47);
    WriteUTF8Fixed(diskNameSnap ?: @"", p + 504, 47);
    mach_port_deallocate(mach_task_self(), host);
    NSData *payloadData = [NSData dataWithBytes:p length:sizeof(p)];
    __weak RemoteManager *weakSelf = self;
    dispatch_queue_t qQueue = q;
    dispatch_async(qQueue, ^{
        RemoteManager *s2 = weakSelf;
        if (!s2) return;
        if (s2->sysSession == session && s2.connected && s2->sock >= 0) {
            struct sockaddr_in d = dstCopy;
            [s2 sendTypeLocked:kPktSysInfo seq:0 token:0 payload:(const uint8_t *)payloadData.bytes plen:(int)payloadData.length to:&d];
        }
        if (s2->sysSession == session) s2->sysSampling = NO;
    });
}

- (void)postMoveLocked:(int)dx dy:(int)dy {
    CGPoint p = MkbCursorPos();
    CGPoint np = CGPointMake(p.x + dx, p.y + dy);
    CGEventType t = kCGEventMouseMoved;
    CGMouseButton mb = kCGMouseButtonLeft;
    if (leftDown) { t = kCGEventLeftMouseDragged; mb = kCGMouseButtonLeft; }
    else if (rightDown) { t = kCGEventRightMouseDragged; mb = kCGMouseButtonRight; }
    else if (middleDown) { t = kCGEventOtherMouseDragged; mb = kCGMouseButtonCenter; }
    CGEventRef e = CGEventCreateMouseEvent(NULL, t, np, mb);
    if (!e) return;
    CGEventSetIntegerValueField(e, kCGEventSourceUserData, kMkbMagic);
    CGEventPost(kCGHIDEventTap, e);
    CFRelease(e);
}

- (void)releaseAllButtonsLocked {
    if (leftDown) { leftDown = NO; PostMouseButton(NO, 0, YES); }
    if (rightDown) { rightDown = NO; PostMouseButton(NO, 1, YES); }
    if (middleDown) { middleDown = NO; PostMouseButton(NO, 2, YES); }
    ResetRemoteClickState();
    remX = 0;
    remY = 0;
    [self clearSeqHistory];
}

- (void)timerTickLocked {
    if (self.scanning) {
        double now = CFAbsoluteTimeGetCurrent();
        if (now > scanEnd) {
            self.scanning = NO;
            [self notifyScanFinishedOnMain];
        } else if (now - lastDiscover >= 0.6) {
            lastDiscover = now;
            [self broadcastDiscoverLocked];
        }
    }
    if (self.connected && sock >= 0) {
        double now = CFAbsoluteTimeGetCurrent();
        if (now - lastRecv > 3.0) {
            [self releaseAllButtonsLocked];
            self.connected = NO;
            clientNameBuf[0] = 0;
            self.clientName = @"";
            [self stopProcSamplingLocked];
            [self stopHardwareInfoLocked];
            [self resetSysStatsLocked];
            [self resetTextSessionStateLocked];
            [self notifyChangedOnMain];
        } else if (now - lastSysInfoSent >= 0.95) {
            lastSysInfoSent = now;
            [self scheduleSysInfoLocked:&clientAddr];
        }
    }
}

@end

// EventTap 在主线程回调：节流后通知 RemoteManager 向安卓端发送物理指针活动包。
// 只检测物理指针设备；MouseKeyBridge 自身合成事件已带 kMkbMagic，在回调中提前过滤。
static void NotePhysicalPointerActivity(void) {
    static CFAbsoluteTime lastNotify = 0;
    CFAbsoluteTime now = CFAbsoluteTimeGetCurrent();
    if (now - lastNotify < 1.2) return;
    lastNotify = now;
    RemoteManager *rm = [RemoteManager shared];
    if (rm) [rm sendPhysicalPointerActivity];
}

// ==================== 设置窗口 ====================

static NSString *AppVersionString(void) {
    NSString *v = [[NSBundle mainBundle] objectForInfoDictionaryKey:@"CFBundleShortVersionString"];
    if (v.length == 0) v = [[NSBundle mainBundle] objectForInfoDictionaryKey:@"CFBundleVersion"];
    return v.length > 0 ? v : @"1.15.1";
}

@interface SettingsController : NSObject <NSTextFieldDelegate, NSWindowDelegate>
- (void)show;
- (void)refreshAll;
@end

@implementation SettingsController {
    NSWindow *win;
    NSButton *cbEnabled, *cbSet1, *cbSet2, *cbInstant, *cbRemote;
    NSButton *btnMod, *btnClearMod;
    NSButton *btnUp1, *btnClearUp1, *btnDown1, *btnClearDown1, *btnMid1, *btnClearMid1;
    NSButton *btnUp2, *btnClearUp2, *btnDown2, *btnClearDown2, *btnMid2, *btnClearMid2;
    NSButton *btnScan;
    NSSegmentedControl *segModMode;
    NSSlider *slSpeed, *slRemoteSpeed;
    NSTextField *lbSpeedVal, *lbRemoteSpeedVal, *lbStatus, *lbHint, *lbFooter;
    NSTextField *tfPort;
    NSPopUpButton *popDevices;
    NSView *docView;
    NSButton *btnGestMission, *btnGestExpose, *btnGestLeft, *btnGestRight, *btnGestShowDesktop, *btnGestStage, *btnGestFour;
    NSButton *btnImportGest;
    NSTimer *speedSaveTimer;
    BOOL speedDirty;
    BOOL refreshPending;
}

static const CGFloat kWinW = 440;
static const CGFloat kWinH = 760;
static const CGFloat kDocH = 1104;

- (instancetype)init {
    if ((self = [super init])) {
        NSNotificationCenter *nc = [NSNotificationCenter defaultCenter];
        [nc addObserver:self selector:@selector(onNotify:) name:@"MKBConfigChanged" object:nil];
        [nc addObserver:self selector:@selector(onNotify:) name:@"MKBEngineStateChanged" object:nil];
        [nc addObserver:self selector:@selector(onNotify:) name:@"MKBRemoteChanged" object:nil];
        [nc addObserver:self selector:@selector(onNotify:) name:@"MKBScanFinished" object:nil];
    }
    return self;
}

- (void)scheduleRefresh {
    if (refreshPending) return;
    refreshPending = YES;
    __weak SettingsController *weakSelf = self;
    dispatch_async(dispatch_get_main_queue(), ^{
        SettingsController *strongSelf = weakSelf;
        if (!strongSelf) return;
        strongSelf->refreshPending = NO;
        if (strongSelf->win && strongSelf->win.isVisible) [strongSelf refreshAll];
    });
}

- (void)onNotify:(NSNotification *)n {
    if (!win || !win.isVisible) return;
    [self scheduleRefresh];
}

- (void)windowWillClose:(NSNotification *)notification {
    (void)notification;
    [self cancelCaptureAndFlushSave];
}

- (void)windowDidResignKey:(NSNotification *)notification {
    (void)notification;
    [self cancelCaptureAndFlushSave];
}

- (void)cancelCaptureAndFlushSave {
    if (gEngine.capturing) [gEngine cancelCapture];
    if (speedSaveTimer) {
        [speedSaveTimer invalidate];
        speedSaveTimer = nil;
    }
    if (speedDirty) {
        speedDirty = NO;
        [gConfig save];
    }
}

- (void)scheduleSpeedSave {
    speedDirty = YES;
    [speedSaveTimer invalidate];
    speedSaveTimer = [NSTimer timerWithTimeInterval:0.3 target:self selector:@selector(flushSpeedSaveTimer:) userInfo:nil repeats:NO];
    [[NSRunLoop mainRunLoop] addTimer:speedSaveTimer forMode:NSRunLoopCommonModes];
}

- (void)flushSpeedSaveTimer:(NSTimer *)timer {
    (void)timer;
    speedSaveTimer = nil;
    if (!speedDirty) return;
    speedDirty = NO;
    [gConfig save];
}

- (NSRect)r:(CGFloat)x top:(CGFloat)yTop w:(CGFloat)w h:(CGFloat)h {
    return NSMakeRect(x, kDocH - yTop - h, w, h);
}

- (NSTextField *)label:(NSString *)s frame:(NSRect)rf font:(NSFont *)f color:(NSColor *)c {
    NSTextField *t = [NSTextField labelWithString:s];
    t.frame = rf;
    if (f) t.font = f;
    t.textColor = c ?: [NSColor labelColor];
    [docView addSubview:t];
    return t;
}

- (NSButton *)pushBtn:(NSString *)title frame:(NSRect)rf tag:(NSInteger)tag action:(SEL)sel {
    NSButton *b = [NSButton buttonWithTitle:title target:self action:sel];
    b.frame = rf;
    b.tag = tag;
    b.bezelStyle = NSBezelStyleRounded;
    [docView addSubview:b];
    return b;
}

- (NSButton *)checkbox:(NSString *)title frame:(NSRect)rf tag:(NSInteger)tag {
    NSButton *b = [NSButton checkboxWithTitle:title target:self action:@selector(onCheck:)];
    b.frame = rf;
    b.tag = tag;
    [docView addSubview:b];
    return b;
}

- (NSButton *)bindRowAtTop:(CGFloat)yTop label:(NSString *)label tag:(NSInteger)tag {
    [self label:label frame:[self r:20 top:yTop + 2 w:110 h:20] font:[NSFont systemFontOfSize:13] color:nil];
    NSButton *b = [self pushBtn:@"" frame:[self r:134 top:yTop w:170 h:26] tag:tag action:@selector(onBindClick:)];
    [self pushBtn:@"清除" frame:[self r:308 top:yTop w:50 h:26] tag:tag action:@selector(onClearClick:)];
    return b;
}

- (NSButton *)gestureRowAtTop:(CGFloat)yTop label:(NSString *)label tag:(NSInteger)tag {
    [self label:label frame:[self r:18 top:yTop + 2 w:146 h:20] font:[NSFont systemFontOfSize:13] color:nil];
    return [self pushBtn:@"" frame:[self r:168 top:yTop w:190 h:26] tag:tag action:@selector(onBindClick:)];
}

- (void)buildWindow {
    win = [[NSWindow alloc] initWithContentRect:NSMakeRect(0, 0, kWinW, kWinH)
                                      styleMask:(NSWindowStyleMaskTitled | NSWindowStyleMaskClosable | NSWindowStyleMaskMiniaturizable)
                                        backing:NSBackingStoreBuffered
                                          defer:NO];
    win.title = [NSString stringWithFormat:@"MouseKeyBridge %@ 设置", AppVersionString()];
    win.delegate = self;
    win.releasedWhenClosed = NO;
    win.appearance = [NSAppearance appearanceNamed:NSAppearanceNameDarkAqua];

    // 内容区可滚动（窗口高度固定，手势快捷键区在下方）
    NSScrollView *scroll = [[NSScrollView alloc] initWithFrame:NSMakeRect(0, 0, kWinW, kWinH)];
    scroll.hasVerticalScroller = YES;
    scroll.autohidesScrollers = YES;
    scroll.drawsBackground = NO;
    scroll.borderType = NSNoBorder;
    docView = [[NSView alloc] initWithFrame:NSMakeRect(0, 0, kWinW, kDocH)];
    scroll.documentView = docView;
    win.contentView = scroll;
    [win center];

    NSFont *fBold21 = [NSFont boldSystemFontOfSize:21];
    NSFont *fBold15 = [NSFont boldSystemFontOfSize:15];
    NSFont *f13 = [NSFont systemFontOfSize:13];
    NSFont *f11 = [NSFont systemFontOfSize:11];

    [self label:[NSString stringWithFormat:@"MouseKeyBridge %@", AppVersionString()] frame:[self r:20 top:16 w:400 h:28] font:fBold21 color:nil];
    [self label:@"键盘映射：滚轮 / 中键 · 手机触控板接收（UDP 45678）· 触控板手势" frame:[self r:20 top:46 w:400 h:18] font:f11 color:[NSColor secondaryLabelColor]];

    cbEnabled = [self checkbox:@"启用映射（键盘映射总开关）" frame:[self r:20 top:74 w:320 h:24] tag:1];

    [self label:@"启用键" frame:[self r:20 top:106 w:56 h:20] font:f13 color:nil];
    btnMod = [self pushBtn:@"未设置" frame:[self r:80 top:100 w:130 h:26] tag:0 action:@selector(onBindClick:)];
    btnClearMod = [self pushBtn:@"清除" frame:[self r:214 top:100 w:50 h:26] tag:0 action:@selector(onClearClick:)];
    segModMode = [[NSSegmentedControl alloc] initWithFrame:[self r:272 top:100 w:148 h:26]];
    segModMode.segmentCount = 2;
    [segModMode setLabel:@"按下切换" forSegment:0];
    [segModMode setLabel:@"按住生效" forSegment:1];
    segModMode.selectedSegment = 0;
    segModMode.target = self;
    segModMode.action = @selector(onModModeChanged:);
    [docView addSubview:segModMode];
    lbHint = [self label:@"点击按钮后按下想用的键；按 Esc 取消" frame:[self r:20 top:132 w:400 h:18] font:f11 color:[NSColor secondaryLabelColor]];

    // 第一套
    [self label:@"第一套（受启用键控制）" frame:[self r:20 top:158 w:280 h:22] font:fBold15 color:nil];
    cbSet1 = [self checkbox:@"启用本套" frame:[self r:306 top:156 w:112 h:24] tag:2];
    btnUp1 = [self bindRowAtTop:188 label:@"滚轮向上" tag:1];
    btnDown1 = [self bindRowAtTop:218 label:@"滚轮向下" tag:2];
    btnMid1 = [self bindRowAtTop:248 label:@"鼠标中键" tag:3];

    // 第二套
    [self label:@"第二套（不看启用键）" frame:[self r:20 top:288 w:260 h:22] font:fBold15 color:nil];
    cbSet2 = [self checkbox:@"启用本套" frame:[self r:306 top:286 w:112 h:24] tag:3];
    btnUp2 = [self bindRowAtTop:318 label:@"滚轮向上" tag:4];
    btnDown2 = [self bindRowAtTop:348 label:@"滚轮向下" tag:5];
    btnMid2 = [self bindRowAtTop:378 label:@"鼠标中键" tag:6];

    // 滚轮
    [self label:@"滚轮" frame:[self r:20 top:418 w:200 h:22] font:fBold15 color:nil];
    [self label:@"滚动速度" frame:[self r:20 top:448 w:70 h:20] font:f13 color:nil];
    slSpeed = [[NSSlider alloc] initWithFrame:[self r:92 top:444 w:250 h:24]];
    slSpeed.minValue = 0.5;
    slSpeed.maxValue = 5.0;
    slSpeed.continuous = YES;
    slSpeed.target = self;
    slSpeed.action = @selector(onSpeedChanged:);
    [docView addSubview:slSpeed];
    lbSpeedVal = [self label:@"1.00×" frame:[self r:348 top:448 w:72 h:20] font:f13 color:nil];
    cbInstant = [self checkbox:@"零延迟滚动（关闭 = 防误触延迟 60ms）" frame:[self r:20 top:476 w:380 h:24] tag:4];

    // 手机触控板（安卓发送端）
    [self label:@"手机触控板（安卓发送端）" frame:[self r:20 top:508 w:320 h:22] font:fBold15 color:nil];
    cbRemote = [self checkbox:@"启用触控板接收（UDP）" frame:[self r:20 top:538 w:340 h:24] tag:5];

    [self label:@"端口" frame:[self r:20 top:572 w:40 h:20] font:f13 color:nil];
    tfPort = [[NSTextField alloc] initWithFrame:[self r:62 top:566 w:76 h:24]];
    tfPort.font = f13;
    tfPort.delegate = self;
    [docView addSubview:tfPort];
    btnScan = [self pushBtn:@"扫描安卓设备" frame:[self r:156 top:566 w:132 h:28] tag:0 action:@selector(onScan:)];

    popDevices = [[NSPopUpButton alloc] initWithFrame:[self r:20 top:606 w:388 h:26] pullsDown:NO];
    [docView addSubview:popDevices];

    [self label:@"灵敏度倍率" frame:[self r:20 top:652 w:84 h:20] font:f13 color:nil];
    slRemoteSpeed = [[NSSlider alloc] initWithFrame:[self r:108 top:648 w:200 h:24]];
    slRemoteSpeed.minValue = 0.5;
    slRemoteSpeed.maxValue = 2.0;
    slRemoteSpeed.continuous = YES;
    slRemoteSpeed.target = self;
    slRemoteSpeed.action = @selector(onRemoteSpeedChanged:);
    [docView addSubview:slRemoteSpeed];
    lbRemoteSpeedVal = [self label:@"1.00×" frame:[self r:314 top:652 w:72 h:20] font:f13 color:nil];

    lbStatus = [self label:@"状态：未启用" frame:[self r:20 top:678 w:400 h:20] font:f13 color:nil];
    // ===== 触控板手势快捷键（可自定义 / 自动读取系统设置） =====
    [self label:@"触控板手势快捷键（Mac 端注入，可自定义）" frame:[self r:20 top:700 w:400 h:22] font:fBold15 color:nil];
    [self label:@"点按钮后按下新组合键（支持 Ctrl / Alt / Shift / Cmd / Fn，Esc 取消）" frame:[self r:20 top:724 w:406 h:18] font:f11 color:[NSColor secondaryLabelColor]];
    btnImportGest = [self pushBtn:@"读取系统快捷键" frame:[self r:20 top:746 w:140 h:28] tag:0 action:@selector(onImportSystemShortcuts:)];
    [self label:@"自动读取“系统设置 → 键盘快捷键 → 调度中心”里当前生效的组合键" frame:[self r:170 top:752 w:256 h:18] font:f11 color:[NSColor secondaryLabelColor]];
    btnGestMission = [self gestureRowAtTop:784 label:@"调度中心（三指上滑）" tag:7];
    btnGestExpose = [self gestureRowAtTop:814 label:@"显示应用窗口（三指下滑）" tag:8];
    btnGestLeft = [self gestureRowAtTop:844 label:@"左桌面/全屏（三指右滑）" tag:9];
    btnGestRight = [self gestureRowAtTop:874 label:@"右桌面/全屏（三指左滑）" tag:10];
    btnGestShowDesktop = [self gestureRowAtTop:904 label:@"显示桌面（四指下滑）" tag:11];
    btnGestStage = [self gestureRowAtTop:934 label:@"台前调度（侧边横滑）" tag:12];
    btnGestFour = [self gestureRowAtTop:964 label:@"四指轻点（自定义）" tag:13];
    [self label:@"启动台（四指上滑）：固定为直接打开 Launchpad.app，不占用快捷键" frame:[self r:20 top:1000 w:406 h:18] font:f11 color:[NSColor secondaryLabelColor]];
    [self label:@"台前调度：先在系统设置绑定开关快捷键，可点“读取系统快捷键”自动填入，也可手动录制" frame:[self r:20 top:1022 w:406 h:18] font:f11 color:[NSColor secondaryLabelColor]];
    [self label:@"四指轻点：默认 Cmd+Q，点击右侧按钮可自行录制；三指轻点不分配功能，不参与自动读取" frame:[self r:20 top:1044 w:406 h:18] font:f11 color:[NSColor secondaryLabelColor]];

    lbFooter = [self label:@"修改即时保存到 /Applications/MouseKeyBridge.ini" frame:[self r:20 top:1072 w:400 h:18] font:f11 color:[NSColor secondaryLabelColor]];
    (void)lbFooter;
}

- (void)show {
    if (!win) [self buildWindow];
    [win makeKeyAndOrderFront:nil];
    [NSApp activateIgnoringOtherApps:YES];
    [self refreshAll];
    if (docView) {
        dispatch_async(dispatch_get_main_queue(), ^{
            [self->docView scrollPoint:NSMakePoint(0, kDocH - kWinH)];
        });
    }
}

- (NSString *)titleForKeyName:(NSString *)name {
    CGKeyCode kc = KeyCodeFromName(name);
    if (kc == kNoKey) return @"未设置";
    return KeyNameForKeyCode(kc);
}

- (void)refreshAll {
    if (!win) return;
    cbEnabled.state = gConfig.enabled ? NSControlStateValueOn : NSControlStateValueOff;
    cbSet1.state = gConfig.set1Enabled ? NSControlStateValueOn : NSControlStateValueOff;
    cbSet2.state = gConfig.set2Enabled ? NSControlStateValueOn : NSControlStateValueOff;
    cbInstant.state = gConfig.instantScroll ? NSControlStateValueOn : NSControlStateValueOff;
    cbRemote.state = gConfig.remoteEnabled ? NSControlStateValueOn : NSControlStateValueOff;
    btnMod.title = [self titleForKeyName:gConfig.modifierKey];
    btnUp1.title = [self titleForKeyName:gConfig.scrollUp];
    btnDown1.title = [self titleForKeyName:gConfig.scrollDown];
    btnMid1.title = [self titleForKeyName:gConfig.middle];
    btnUp2.title = [self titleForKeyName:gConfig.scrollUp2];
    btnDown2.title = [self titleForKeyName:gConfig.scrollDown2];
    btnMid2.title = [self titleForKeyName:gConfig.middle2];
    btnGestMission.title = gConfig.gestureMission ?: @"Ctrl+Up";
    btnGestExpose.title = gConfig.gestureExpose ?: @"Ctrl+Down";
    btnGestLeft.title = gConfig.gestureSpaceLeft ?: @"Ctrl+Left";
    btnGestRight.title = gConfig.gestureSpaceRight ?: @"Ctrl+Right";
    btnGestShowDesktop.title = gConfig.gestureShowDesktop ?: @"Fn+F11";
    btnGestStage.title = gConfig.gestureStageManager.length > 0 ? gConfig.gestureStageManager : @"未设置（点击录制）";
    btnGestFour.title = gConfig.gestureFourTap.length > 0 ? gConfig.gestureFourTap : @"Cmd+Q（点击录制）";
    segModMode.selectedSegment = [gConfig.modifierMode isEqualToString:@"hold"] ? 1 : 0;
    slSpeed.doubleValue = gConfig.scrollSpeed;
    lbSpeedVal.stringValue = [NSString stringWithFormat:@"%.2f×", gConfig.scrollSpeed];
    slRemoteSpeed.doubleValue = gConfig.remoteSpeed;
    lbRemoteSpeedVal.stringValue = [NSString stringWithFormat:@"%.2f×", gConfig.remoteSpeed];
    if (![tfPort.currentEditor isKindOfClass:[NSTextView class]]) {
        tfPort.stringValue = [NSString stringWithFormat:@"%d", gConfig.remotePort];
    }
    NSString *st = [gRemote statusText];
    lbStatus.stringValue = [NSString stringWithFormat:@"状态：%@", st];
    lbHint.stringValue = gEngine.capturing ? @"正在录制：请按下想用的键/组合键；按 Esc 取消" : @"点击按钮后按下想用的键；按 Esc 取消";
    lbHint.textColor = gEngine.capturing ? [NSColor systemOrangeColor] : [NSColor secondaryLabelColor];

    [popDevices removeAllItems];
    NSArray *devs = [gRemote devicesSnapshot];
    if (devs.count == 0) {
        [popDevices addItemWithTitle:@"（扫描到的安卓设备）"];
    } else {
        for (NSDictionary *d in devs) {
            [popDevices addItemWithTitle:[NSString stringWithFormat:@"%@ (%@)", d[@"name"], d[@"ip"]]];
        }
    }
    if (gRemote.scanning) {
        lbStatus.stringValue = @"状态：正在扫描局域网内的安卓设备…";
    }
}

- (void)onCheck:(NSButton *)sender {
    BOOL on = (sender.state == NSControlStateValueOn);
    switch (sender.tag) {
        case 1: gConfig.enabled = on; break;
        case 2: gConfig.set1Enabled = on; break;
        case 3: gConfig.set2Enabled = on; break;
        case 4: gConfig.instantScroll = on; break;
        case 5: gConfig.remoteEnabled = on; break;
        default: break;
    }
    ApplyConfigChange();
}

- (void)onModModeChanged:(NSSegmentedControl *)sender {
    gConfig.modifierMode = (sender.selectedSegment == 1) ? @"hold" : @"toggle";
    ApplyConfigChange();
}

- (void)onBindClick:(NSButton *)sender {
    [gEngine beginCapture:sender.tag];
}

- (void)onClearClick:(NSButton *)sender {
    switch (sender.tag) {
        case 0: gConfig.modifierKey = @""; break;
        case 1: gConfig.scrollUp = @""; break;
        case 2: gConfig.scrollDown = @""; break;
        case 3: gConfig.middle = @""; break;
        case 4: gConfig.scrollUp2 = @""; break;
        case 5: gConfig.scrollDown2 = @""; break;
        case 6: gConfig.middle2 = @""; break;
        default: break;
    }
    ApplyConfigChange();
}

- (void)onSpeedChanged:(NSSlider *)sender {
    gConfig.scrollSpeed = (float)sender.doubleValue;
    lbSpeedVal.stringValue = [NSString stringWithFormat:@"%.2f×", gConfig.scrollSpeed];
    [self scheduleSpeedSave];
}

- (void)onRemoteSpeedChanged:(NSSlider *)sender {
    gConfig.remoteSpeed = (float)sender.doubleValue;
    lbRemoteSpeedVal.stringValue = [NSString stringWithFormat:@"%.2f×", gConfig.remoteSpeed];
    [self scheduleSpeedSave];
}

- (void)onScan:(id)sender {
    if (!gConfig.remoteEnabled) {
        ShowAlert(@"请先启用触控板接收", @"在设置窗口勾选「启用触控板接收（UDP）」后，再扫描局域网内的安卓发送端。");
        return;
    }
    [gRemote startScan];
}

- (void)onImportSystemShortcuts:(id)sender {
    NSDictionary *hot = (__bridge_transfer NSDictionary *)CFPreferencesCopyAppValue(
            CFSTR("AppleSymbolicHotKeys"), CFSTR("com.apple.symbolichotkeys"));
    if (![hot isKindOfClass:[NSDictionary class]]) {
        NSString *p = [NSHomeDirectory() stringByAppendingPathComponent:@"Library/Preferences/com.apple.symbolichotkeys.plist"];
        hot = [NSDictionary dictionaryWithContentsOfFile:p];
    }
    NSMutableArray *done = [NSMutableArray array];
    NSMutableArray *miss = [NSMutableArray array];
    struct { int sid; NSString *name; int slot; } items[] = {
        {32, @"调度中心", 1},
        {33, @"显示应用窗口", 2},
        {79, @"左桌面/全屏", 3},
        {81, @"右桌面/全屏", 4},
        {36, @"显示桌面", 5},
        {222, @"台前调度", 6}, // macOS 15：调度中心下的“打开/关闭台前调度”
    };
    for (int i = 0; i < 6; i++) {
        int st = 2;
        NSString *v = SystemHotkeyCombo(hot, items[i].sid, &st);
        if (v.length > 0 && ParseCombo(v, NULL, NULL)) {
            switch (items[i].slot) {
                case 1: gConfig.gestureMission = v; break;
                case 2: gConfig.gestureExpose = v; break;
                case 3: gConfig.gestureSpaceLeft = v; break;
                case 4: gConfig.gestureSpaceRight = v; break;
                case 5: gConfig.gestureShowDesktop = v; break;
                case 6: gConfig.gestureStageManager = v; break;
                default: break;
            }
            [done addObject:[NSString stringWithFormat:@"%@：%@", items[i].name, v]];
        } else {
            NSString *why = (st == 1) ? @"系统里已关闭" : @"未找到，保留原值";
            [miss addObject:[NSString stringWithFormat:@"%@：%@", items[i].name, why]];
        }
    }
    [gConfig save];
    [[NSNotificationCenter defaultCenter] postNotificationName:@"MKBConfigChanged" object:nil];

    NSMutableString *msg = [NSMutableString string];
    if (done.count > 0) {
        [msg appendString:@"已读取：\n"];
        [msg appendString:[done componentsJoinedByString:@"\n"]];
        [msg appendString:@"\n"];
    }
    if (miss.count > 0) {
        if (msg.length > 0) [msg appendString:@"\n"];
        [msg appendString:@"未读取（可手动点按钮录制）：\n"];
        [msg appendString:[miss componentsJoinedByString:@"\n"]];
    }
    if (msg.length == 0) msg = [NSMutableString stringWithString:@"未读取到系统快捷键"];
    ShowAlert(@"读取系统快捷键结果", msg);
}

- (void)controlTextDidEndEditing:(NSNotification *)obj {
    if (obj.object == tfPort) {
        int p = [tfPort.stringValue intValue];
        if (p < 1024 || p > 65535) p = kDefaultPort;
        gConfig.remotePort = p;
        tfPort.stringValue = [NSString stringWithFormat:@"%d", p];
        ApplyConfigChange();
    }
}

@end

// ==================== 菜单栏 / 应用代理 ====================

@interface AppDelegate : NSObject <NSApplicationDelegate>
- (void)applyConfigChange;
@end

@implementation AppDelegate {
    NSStatusItem *statusItem;
    NSMenu *menu;
    NSMenuItem *miEnabled;
    NSMenuItem *miOpen;
    NSMenuItem *miRemote;
    NSMenuItem *miRemoteStatus;
    NSMenuItem *miScan;
    NSMenuItem *miAutoStart;
    NSMenuItem *miQuit;
    SettingsController *settings;
    NSImage *iconIdle;
    NSImage *iconActive;
    BOOL menuRefreshPending;
}

static NSImage *MakeIconImage(BOOL active) {
    NSImage *img = [[NSImage alloc] initWithSize:NSMakeSize(18, 18)];
    [img lockFocus];
    NSRect bg = NSMakeRect(1, 1, 16, 16);
    NSBezierPath *bp = [NSBezierPath bezierPathWithRoundedRect:bg xRadius:4 yRadius:4];
    if (active) [[NSColor colorWithCalibratedRed:1.0 green:0.55 blue:0.0 alpha:1.0] setFill];
    else [[NSColor colorWithCalibratedRed:0.12 green:0.44 blue:0.90 alpha:1.0] setFill];
    [bp fill];
    [[NSColor whiteColor] setStroke];
    NSBezierPath *body = [NSBezierPath bezierPathWithRoundedRect:NSMakeRect(5.5, 3.5, 7, 11) xRadius:3.5 yRadius:3.5];
    body.lineWidth = 1.4;
    [body stroke];
    NSBezierPath *line = [NSBezierPath bezierPath];
    [line moveToPoint:NSMakePoint(9, 10.6)];
    [line lineToPoint:NSMakePoint(9, 13)];
    line.lineWidth = 1.2;
    [line stroke];
    [[NSColor whiteColor] setFill];
    NSBezierPath *dot = [NSBezierPath bezierPathWithOvalInRect:NSMakeRect(8.0, 5.0, 2.0, 2.0)];
    [dot fill];
    [img unlockFocus];
    return img;
}

- (void)applicationDidFinishLaunching:(NSNotification *)notification {
    gConfig = [AppConfig loadConfig];
    RefreshDoubleClickInterval();
    SyncAutoStartPlist();
    [gConfig save];
    gEngine = [[Engine alloc] init];
    gRemote = [RemoteManager shared];
    settings = [[SettingsController alloc] init];

    [[NSNotificationCenter defaultCenter] addObserver:self selector:@selector(onStateNotify:) name:@"MKBEngineStateChanged" object:nil];
    [[NSNotificationCenter defaultCenter] addObserver:self selector:@selector(onStateNotify:) name:@"MKBRemoteChanged" object:nil];
    [[NSNotificationCenter defaultCenter] addObserver:self selector:@selector(onStateNotify:) name:@"MKBConfigChanged" object:nil];
    [[NSNotificationCenter defaultCenter] addObserver:self selector:@selector(onStateNotify:) name:@"MKBScanFinished" object:nil];

    [self buildStatusItem];
    [gEngine start];
    if (gConfig.remoteEnabled) [gRemote startWithPort:gConfig.remotePort];

    NSDictionary *opts = @{(__bridge NSString *)kAXTrustedCheckOptionPrompt: @YES};
    AXIsProcessTrustedWithOptions((__bridge CFDictionaryRef)opts);
    [self refreshMenu];
}

- (void)applicationWillTerminate:(NSNotification *)notification {
    [gEngine shutdown];
    [gRemote stop];
    [gConfig save];
}

- (void)applicationDidBecomeActive:(NSNotification *)notification {
    RefreshDoubleClickInterval();
}

- (BOOL)applicationShouldTerminateAfterLastWindowClosed:(NSApplication *)sender {
    return NO;
}

- (void)buildStatusItem {
    statusItem = [[NSStatusBar systemStatusBar] statusItemWithLength:NSSquareStatusItemLength];
    iconIdle = MakeIconImage(NO);
    iconActive = MakeIconImage(YES);
    statusItem.button.image = iconIdle;
    menu = [[NSMenu alloc] init];

    miEnabled = [[NSMenuItem alloc] initWithTitle:@"启用映射" action:@selector(menuToggleEnabled:) keyEquivalent:@""];
    miEnabled.target = self;
    [menu addItem:miEnabled];

    miOpen = [[NSMenuItem alloc] initWithTitle:@"键位设置…" action:@selector(menuOpenSettings:) keyEquivalent:@","];
    miOpen.target = self;
    [menu addItem:miOpen];

    [menu addItem:[NSMenuItem separatorItem]];

    miRemote = [[NSMenuItem alloc] initWithTitle:@"触控板接收" action:@selector(menuToggleRemote:) keyEquivalent:@""];
    miRemote.target = self;
    [menu addItem:miRemote];

    miRemoteStatus = [[NSMenuItem alloc] initWithTitle:@"触控板：未启用" action:nil keyEquivalent:@""];
    miRemoteStatus.enabled = NO;
    [menu addItem:miRemoteStatus];

    miScan = [[NSMenuItem alloc] initWithTitle:@"扫描安卓设备" action:@selector(menuScan:) keyEquivalent:@""];
    miScan.target = self;
    [menu addItem:miScan];

    [menu addItem:[NSMenuItem separatorItem]];

    miAutoStart = [[NSMenuItem alloc] initWithTitle:@"开机自启动" action:@selector(menuToggleAutoStart:) keyEquivalent:@""];
    miAutoStart.target = self;
    [menu addItem:miAutoStart];

    [menu addItem:[NSMenuItem separatorItem]];

    miQuit = [[NSMenuItem alloc] initWithTitle:@"退出 MouseKeyBridge" action:@selector(menuQuit:) keyEquivalent:@"q"];
    miQuit.target = self;
    [menu addItem:miQuit];

    statusItem.menu = menu;
}

- (void)scheduleMenuRefresh {
    if (menuRefreshPending) return;
    menuRefreshPending = YES;
    __weak AppDelegate *weakSelf = self;
    dispatch_async(dispatch_get_main_queue(), ^{
        AppDelegate *strongSelf = weakSelf;
        if (!strongSelf) return;
        strongSelf->menuRefreshPending = NO;
        [strongSelf refreshMenu];
    });
}

- (void)onStateNotify:(NSNotification *)n {
    [self scheduleMenuRefresh];
}

- (void)refreshMenu {
    miEnabled.state = gConfig.enabled ? NSControlStateValueOn : NSControlStateValueOff;
    miAutoStart.state = gConfig.autoStart ? NSControlStateValueOn : NSControlStateValueOff;
    miRemote.state = gConfig.remoteEnabled ? NSControlStateValueOn : NSControlStateValueOff;
    miRemoteStatus.title = [NSString stringWithFormat:@"触控板：%@", [gRemote statusText]];
    BOOL active = gConfig.enabled && gConfig.set1Enabled && KeyCodeFromName(gConfig.modifierKey) != kNoKey && gEngine.modifierActive;
    statusItem.button.image = active ? iconActive : iconIdle;
}

- (void)applyConfigChange {
    [gConfig save];
    [gEngine refreshFromConfig];
    if (gConfig.remoteEnabled) {
        if (!gRemote.running || gRemote.port != gConfig.remotePort) {
            [gRemote startWithPort:gConfig.remotePort];
        }
    } else {
        if (gRemote.running) [gRemote stop];
    }
    [[NSNotificationCenter defaultCenter] postNotificationName:@"MKBConfigChanged" object:nil];
    [[NSNotificationCenter defaultCenter] postNotificationName:@"MKBEngineStateChanged" object:nil];
}

- (void)menuToggleEnabled:(id)sender {
    gConfig.enabled = !gConfig.enabled;
    ApplyConfigChange();
}

- (void)menuOpenSettings:(id)sender {
    [settings show];
}

- (void)menuToggleRemote:(id)sender {
    gConfig.remoteEnabled = !gConfig.remoteEnabled;
    ApplyConfigChange();
}

- (void)menuToggleAutoStart:(id)sender {
    gConfig.autoStart = !gConfig.autoStart;
    SyncAutoStartPlist();
    [gConfig save];
    [self refreshMenu];
}

- (void)menuScan:(id)sender {
    if (!gConfig.remoteEnabled) {
        ShowAlert(@"请先启用触控板接收", @"在设置窗口勾选「启用触控板接收（UDP）」后，再扫描局域网内的安卓发送端。");
        return;
    }
    ApplyConfigChange();
    [gRemote startScan];
}

- (void)menuQuit:(id)sender {
    [NSApp terminate:nil];
}

@end

static void ApplyConfigChange(void) {
    [gDelegate applyConfigChange];
}

static void ShowAlert(NSString *title, NSString *text) {
    NSAlert *a = [[NSAlert alloc] init];
    a.messageText = title;
    a.informativeText = text;
    [a addButtonWithTitle:@"好"];
    [a runModal];
}

int main(int argc, const char *argv[]) {
    @autoreleasepool {
        NSApplication *app = [NSApplication sharedApplication];
        gDelegate = [[AppDelegate alloc] init];
        app.delegate = gDelegate;
        [app setActivationPolicy:NSApplicationActivationPolicyAccessory];
        [app run];
    }
    return 0;
}