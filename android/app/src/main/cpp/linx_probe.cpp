#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

#include <sstream>
#include <string>
#include <vector>

#define LOG_TAG "LinxProbe"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// KGSL definitions (Qualcomm Adreno kernel interface)
struct kgsl_device_getproperty {
    unsigned int type;
    void* value;
    size_t sizebytes;
};

struct kgsl_devinfo {
    unsigned int device_id;
    unsigned int chip_id;
    unsigned int mmu_enabled;
    unsigned long gmem_gpubaseaddr;
    unsigned int gpu_id;
    size_t gmem_sizebytes;
};

constexpr unsigned int KGSL_PROP_DEVICE_INFO = 0x1;
constexpr unsigned long IOCTL_KGSL_DEVICE_GETPROPERTY =
    _IOWR(0x09, 0x02, struct kgsl_device_getproperty);

// Minimal Vulkan ABI structs for dynamic probing without header coupling
using VkResult = int32_t;
using VkStructureType = int32_t;
using VkFlags = uint32_t;
using VkInstance = void*;
using VkPhysicalDevice = void*;

struct VkApplicationInfo {
    VkStructureType sType;
    const void* pNext;
    const char* pApplicationName;
    uint32_t applicationVersion;
    const char* pEngineName;
    uint32_t engineVersion;
    uint32_t apiVersion;
};

struct VkInstanceCreateInfo {
    VkStructureType sType;
    const void* pNext;
    VkFlags flags;
    const VkApplicationInfo* pApplicationInfo;
    uint32_t enabledLayerCount;
    const char* const* ppEnabledLayerNames;
    uint32_t enabledExtensionCount;
    const char* const* ppEnabledExtensionNames;
};

struct VkPhysicalDevicePropertiesPartial {
    uint32_t apiVersion;
    uint32_t driverVersion;
    uint32_t vendorID;
    uint32_t deviceID;
    uint32_t deviceType;
    char deviceName[256];
    uint8_t padding[1024];
};

// Minimal EGL/GLES ABI for dynamic probing
using EGLDisplay = void*;
using EGLConfig = void*;
using EGLContext = void*;
using EGLSurface = void*;
using EGLBoolean = unsigned int;
using EGLint = int32_t;
using EGLNativeDisplayType = void*;

constexpr EGLDisplay EGL_NO_DISPLAY = nullptr;
constexpr EGLContext EGL_NO_CONTEXT = nullptr;
constexpr EGLSurface EGL_NO_SURFACE = nullptr;
constexpr EGLint EGL_SURFACE_TYPE = 0x3033;
constexpr EGLint EGL_PBUFFER_BIT = 0x0001;
constexpr EGLint EGL_RENDERABLE_TYPE = 0x3040;
constexpr EGLint EGL_OPENGL_ES2_BIT = 0x0004;
constexpr EGLint EGL_RED_SIZE = 0x3024;
constexpr EGLint EGL_GREEN_SIZE = 0x3023;
constexpr EGLint EGL_BLUE_SIZE = 0x3022;
constexpr EGLint EGL_NONE = 0x3038;
constexpr EGLint EGL_CONTEXT_CLIENT_VERSION = 0x3098;
constexpr EGLint EGL_WIDTH = 0x3057;
constexpr EGLint EGL_HEIGHT = 0x3056;
constexpr unsigned int GL_VENDOR = 0x1F00;
constexpr unsigned int GL_RENDERER = 0x1F01;
constexpr unsigned int GL_VERSION = 0x1F02;

std::string jsonEscape(const std::string& input) {
    std::string out;
    out.reserve(input.size() + 8);
    for (unsigned char c : input) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out += static_cast<char>(c);
                }
        }
    }
    return out;
}

std::string decodeAdrenoChipId(uint32_t chipId) {
    if (chipId == 0x43051401 || chipId == 0x43051400) {
        return "Adreno 750 (Snapdragon 8 Gen 3)";
    }
    uint32_t core = (chipId >> 24) & 0xFF;
    uint32_t major = (chipId >> 16) & 0xFF;
    uint32_t minor = (chipId >> 8) & 0xFF;
    uint32_t patch = chipId & 0xFF;
    char buf[96];
    if (core == 0x43) {
        snprintf(buf, sizeof(buf), "Adreno Gen7 (0x%08x)", chipId);
    } else {
        snprintf(buf, sizeof(buf), "Adreno %u.%u.%u.%u (0x%08x)", core, major, minor, patch, chipId);
    }
    return buf;
}

bool containsIgnoreCase(const std::string& haystack, const char* needle) {
    std::string h = haystack;
    std::string n = needle;
    for (char& c : h) c = static_cast<char>(tolower(static_cast<unsigned char>(c)));
    for (char& c : n) c = static_cast<char>(tolower(static_cast<unsigned char>(c)));
    return h.find(n) != std::string::npos;
}

bool testPrivateElfExec(const std::string& binDir, std::string& detailOut) {
    if (binDir.empty()) {
        detailOut = "Empty private bin directory";
        return false;
    }

    mkdir(binDir.c_str(), 0755);
    std::string probePath = binDir + "/linx_exec_probe";

    // Build a minimal valid 132-byte static AArch64 ELF that calls exit_group(42).
    uint8_t elf[132];
    memset(elf, 0, sizeof(elf));

    auto* ehdr = reinterpret_cast<Elf64_Ehdr*>(elf);
    ehdr->e_ident[EI_MAG0] = ELFMAG0;
    ehdr->e_ident[EI_MAG1] = ELFMAG1;
    ehdr->e_ident[EI_MAG2] = ELFMAG2;
    ehdr->e_ident[EI_MAG3] = ELFMAG3;
    ehdr->e_ident[EI_CLASS] = ELFCLASS64;
    ehdr->e_ident[EI_DATA] = ELFDATA2LSB;
    ehdr->e_ident[EI_VERSION] = EV_CURRENT;
    ehdr->e_type = ET_EXEC;
    ehdr->e_machine = EM_AARCH64;
    ehdr->e_version = EV_CURRENT;
    ehdr->e_entry = 0x400078;
    ehdr->e_phoff = sizeof(Elf64_Ehdr);
    ehdr->e_ehsize = sizeof(Elf64_Ehdr);
    ehdr->e_phentsize = sizeof(Elf64_Phdr);
    ehdr->e_phnum = 1;

    auto* phdr = reinterpret_cast<Elf64_Phdr*>(elf + sizeof(Elf64_Ehdr));
    phdr->p_type = PT_LOAD;
    phdr->p_flags = PF_R | PF_X;
    phdr->p_offset = 0;
    phdr->p_vaddr = 0x400000;
    phdr->p_paddr = 0x400000;
    phdr->p_filesz = sizeof(elf);
    phdr->p_memsz = sizeof(elf);
    phdr->p_align = 0x1000;

    // AArch64 instructions at offset 120 (0x400078):
    //   mov x0, #42   -> 0xd2800540
    //   mov x8, #94   -> 0xd2800bc8 (__NR_exit_group)
    //   svc #0        -> 0xd4000001
    uint32_t code[3] = {0xd2800540u, 0xd2800bc8u, 0xd4000001u};
    memcpy(elf + sizeof(Elf64_Ehdr) + sizeof(Elf64_Phdr), code, sizeof(code));

    unlink(probePath.c_str());
    int fd = open(probePath.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0755);
    if (fd < 0) {
        detailOut = std::string("open failed: ") + strerror(errno);
        return false;
    }
    ssize_t written = write(fd, elf, sizeof(elf));
    close(fd);
    if (written != static_cast<ssize_t>(sizeof(elf))) {
        detailOut = "write failed";
        return false;
    }
    chmod(probePath.c_str(), 0755);

    pid_t pid = fork();
    if (pid < 0) {
        detailOut = std::string("fork failed: ") + strerror(errno);
        return false;
    }
    if (pid == 0) {
        char* const argv[] = {const_cast<char*>(probePath.c_str()), nullptr};
        char* const envp[] = {nullptr};
        execve(probePath.c_str(), argv, envp);
        _exit(127);
    }

    int status = 0;
    if (waitpid(pid, &status, 0) < 0) {
        detailOut = std::string("waitpid failed: ") + strerror(errno);
        return false;
    }
    if (WIFEXITED(status) && WEXITSTATUS(status) == 42) {
        detailOut = "PASS (AArch64 ELF in private app dir exited with code 42)";
        return true;
    }
    char buf[96];
    if (WIFEXITED(status)) {
        snprintf(buf, sizeof(buf), "FAIL (exit code %d; SELinux/W^X may have blocked execve)", WEXITSTATUS(status));
    } else if (WIFSIGNALED(status)) {
        snprintf(buf, sizeof(buf), "FAIL (killed by signal %d)", WTERMSIG(status));
    } else {
        snprintf(buf, sizeof(buf), "FAIL (status 0x%x)", status);
    }
    detailOut = buf;
    return false;
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_dev_linx_app_nativebridge_LinxProbeBridge_nativeRunHardwareProbe(
    JNIEnv* env,
    jclass,
    jstring jPrivateBinDir) {

    const char* cBinDir = jPrivateBinDir ? env->GetStringUTFChars(jPrivateBinDir, nullptr) : nullptr;
    std::string privateBinDir = cBinDir ? cBinDir : "";
    if (cBinDir) env->ReleaseStringUTFChars(jPrivateBinDir, cBinDir);

    // 1. KGSL Direct Hardware Probe
    bool kgslAvailable = false;
    uint32_t kgslChipId = 0;
    bool kgslMmuEnabled = false;
    size_t kgslGmemBytes = 0;
    std::string kgslGpuName = "Unavailable";
    std::string kgslError;

    int kgslFd = open("/dev/kgsl-3d0", O_RDWR);
    if (kgslFd >= 0) {
        kgsl_devinfo info{};
        kgsl_device_getproperty prop{};
        prop.type = KGSL_PROP_DEVICE_INFO;
        prop.value = &info;
        prop.sizebytes = sizeof(info);
        if (ioctl(kgslFd, IOCTL_KGSL_DEVICE_GETPROPERTY, &prop) == 0) {
            kgslAvailable = true;
            kgslChipId = info.chip_id;
            kgslMmuEnabled = info.mmu_enabled != 0;
            kgslGmemBytes = info.gmem_sizebytes;
            kgslGpuName = decodeAdrenoChipId(kgslChipId);
        } else {
            kgslError = std::string("KGSL ioctl failed: ") + strerror(errno);
        }
        close(kgslFd);
    } else {
        kgslError = std::string("open(/dev/kgsl-3d0) failed: ") + strerror(errno);
    }

    // 2. Ashmem & memfd & page size
    bool ashmemAvailable = false;
    int ashFd = open("/dev/ashmem", O_RDWR);
    if (ashFd >= 0) {
        ashmemAvailable = true;
        close(ashFd);
    }

    bool memfdAvailable = false;
#ifdef __NR_memfd_create
    int mfd = static_cast<int>(syscall(__NR_memfd_create, "linx_probe", 0));
    if (mfd >= 0) {
        memfdAvailable = true;
        close(mfd);
    }
#endif
    long pageSize = sysconf(_SC_PAGESIZE);

    // 3. Vulkan Hardware Probe (dlopen libvulkan.so)
    bool vulkanAvailable = false;
    std::string vulkanDeviceName = "Unavailable";
    std::string vulkanApiVersion = "0.0.0";
    uint32_t vulkanVendorId = 0;
    std::string vulkanError;

    void* vkLib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (vkLib) {
        using PFN_vkCreateInstance = VkResult (*)(const VkInstanceCreateInfo*, const void*, VkInstance*);
        using PFN_vkDestroyInstance = void (*)(VkInstance, const void*);
        using PFN_vkEnumeratePhysicalDevices = VkResult (*)(VkInstance, uint32_t*, VkPhysicalDevice*);
        using PFN_vkGetPhysicalDeviceProperties = void (*)(VkPhysicalDevice, VkPhysicalDevicePropertiesPartial*);

        auto pCreateInstance = reinterpret_cast<PFN_vkCreateInstance>(dlsym(vkLib, "vkCreateInstance"));
        auto pDestroyInstance = reinterpret_cast<PFN_vkDestroyInstance>(dlsym(vkLib, "vkDestroyInstance"));
        auto pEnumDevs = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(dlsym(vkLib, "vkEnumeratePhysicalDevices"));
        auto pGetProps = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties>(dlsym(vkLib, "vkGetPhysicalDeviceProperties"));

        if (pCreateInstance && pDestroyInstance && pEnumDevs && pGetProps) {
            VkApplicationInfo appInfo{};
            appInfo.sType = 0;  // VK_STRUCTURE_TYPE_APPLICATION_INFO
            appInfo.pApplicationName = "LinxProbe";
            appInfo.apiVersion = (1u << 22) | (1u << 12);  // Vulkan 1.1

            VkInstanceCreateInfo ci{};
            ci.sType = 1;  // VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO
            ci.pApplicationInfo = &appInfo;

            VkInstance inst = nullptr;
            if (pCreateInstance(&ci, nullptr, &inst) == 0 && inst) {
                uint32_t count = 0;
                if (pEnumDevs(inst, &count, nullptr) == 0 && count > 0) {
                    std::vector<VkPhysicalDevice> devs(count);
                    if (pEnumDevs(inst, &count, devs.data()) == 0 && count > 0) {
                        VkPhysicalDevicePropertiesPartial props{};
                        pGetProps(devs[0], &props);
                        vulkanAvailable = true;
                        vulkanDeviceName = props.deviceName;
                        vulkanVendorId = props.vendorID;
                        char ver[32];
                        snprintf(ver, sizeof(ver), "%u.%u.%u",
                                 (props.apiVersion >> 22) & 0x7Fu,
                                 (props.apiVersion >> 12) & 0x3FFu,
                                 props.apiVersion & 0xFFFu);
                        vulkanApiVersion = ver;
                    }
                } else {
                    vulkanError = "No Vulkan physical devices found";
                }
                pDestroyInstance(inst, nullptr);
            } else {
                vulkanError = "vkCreateInstance failed";
            }
        } else {
            vulkanError = "Missing Vulkan symbols";
        }
        dlclose(vkLib);
    } else {
        vulkanError = "dlopen(libvulkan.so) failed";
    }

    // 4. EGL / GLES3 Hardware Probe
    bool eglAvailable = false;
    std::string glVendor = "Unavailable";
    std::string glRenderer = "Unavailable";
    std::string glVersion = "Unavailable";

    void* eglLib = dlopen("libEGL.so", RTLD_NOW | RTLD_LOCAL);
    void* glesLib = dlopen("libGLESv2.so", RTLD_NOW | RTLD_LOCAL);
    if (eglLib && glesLib) {
        using PFN_eglGetDisplay = EGLDisplay (*)(EGLNativeDisplayType);
        using PFN_eglInitialize = EGLBoolean (*)(EGLDisplay, EGLint*, EGLint*);
        using PFN_eglChooseConfig = EGLBoolean (*)(EGLDisplay, const EGLint*, EGLConfig*, EGLint, EGLint*);
        using PFN_eglCreatePbufferSurface = EGLSurface (*)(EGLDisplay, EGLConfig, const EGLint*);
        using PFN_eglCreateContext = EGLContext (*)(EGLDisplay, EGLConfig, EGLContext, const EGLint*);
        using PFN_eglMakeCurrent = EGLBoolean (*)(EGLDisplay, EGLSurface, EGLSurface, EGLContext);
        using PFN_eglDestroySurface = EGLBoolean (*)(EGLDisplay, EGLSurface);
        using PFN_eglDestroyContext = EGLBoolean (*)(EGLDisplay, EGLContext);
        using PFN_eglTerminate = EGLBoolean (*)(EGLDisplay);
        using PFN_glGetString = const unsigned char* (*)(unsigned int);

        auto pGetDisplay = reinterpret_cast<PFN_eglGetDisplay>(dlsym(eglLib, "eglGetDisplay"));
        auto pInit = reinterpret_cast<PFN_eglInitialize>(dlsym(eglLib, "eglInitialize"));
        auto pChooseConfig = reinterpret_cast<PFN_eglChooseConfig>(dlsym(eglLib, "eglChooseConfig"));
        auto pCreatePbuf = reinterpret_cast<PFN_eglCreatePbufferSurface>(dlsym(eglLib, "eglCreatePbufferSurface"));
        auto pCreateCtx = reinterpret_cast<PFN_eglCreateContext>(dlsym(eglLib, "eglCreateContext"));
        auto pMakeCurrent = reinterpret_cast<PFN_eglMakeCurrent>(dlsym(eglLib, "eglMakeCurrent"));
        auto pDestroySurf = reinterpret_cast<PFN_eglDestroySurface>(dlsym(eglLib, "eglDestroySurface"));
        auto pDestroyCtx = reinterpret_cast<PFN_eglDestroyContext>(dlsym(eglLib, "eglDestroyContext"));
        auto pTerminate = reinterpret_cast<PFN_eglTerminate>(dlsym(eglLib, "eglTerminate"));
        auto pGlGetString = reinterpret_cast<PFN_glGetString>(dlsym(glesLib, "glGetString"));

        if (pGetDisplay && pInit && pChooseConfig && pCreatePbuf && pCreateCtx &&
            pMakeCurrent && pDestroySurf && pDestroyCtx && pTerminate && pGlGetString) {
            EGLDisplay dpy = pGetDisplay(nullptr);
            if (dpy != EGL_NO_DISPLAY && pInit(dpy, nullptr, nullptr)) {
                const EGLint cfgAttribs[] = {
                    EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
                    EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                    EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8,
                    EGL_NONE
                };
                EGLConfig cfg = nullptr;
                EGLint numCfg = 0;
                if (pChooseConfig(dpy, cfgAttribs, &cfg, 1, &numCfg) && numCfg > 0) {
                    const EGLint pbufAttribs[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
                    const EGLint ctxAttribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
                    EGLSurface surf = pCreatePbuf(dpy, cfg, pbufAttribs);
                    EGLContext ctx = pCreateCtx(dpy, cfg, EGL_NO_CONTEXT, ctxAttribs);
                    if (surf != EGL_NO_SURFACE && ctx != EGL_NO_CONTEXT &&
                        pMakeCurrent(dpy, surf, surf, ctx)) {
                        const unsigned char* v = pGlGetString(GL_VENDOR);
                        const unsigned char* r = pGlGetString(GL_RENDERER);
                        const unsigned char* gv = pGlGetString(GL_VERSION);
                        if (v) glVendor = reinterpret_cast<const char*>(v);
                        if (r) glRenderer = reinterpret_cast<const char*>(r);
                        if (gv) glVersion = reinterpret_cast<const char*>(gv);
                        eglAvailable = true;
                        pMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
                    }
                    if (ctx != EGL_NO_CONTEXT) pDestroyCtx(dpy, ctx);
                    if (surf != EGL_NO_SURFACE) pDestroySurf(dpy, surf);
                }
                pTerminate(dpy);
            }
        }
    }
    if (glesLib) dlclose(glesLib);
    if (eglLib) dlclose(eglLib);

    bool isSoftware = containsIgnoreCase(glRenderer, "swiftshader") ||
                      containsIgnoreCase(glRenderer, "llvmpipe") ||
                      containsIgnoreCase(vulkanDeviceName, "swiftshader") ||
                      containsIgnoreCase(vulkanDeviceName, "llvmpipe");

    // 5. Private Directory ELF Execution Probe
    std::string execDetail;
    bool execPassed = testPrivateElfExec(privateBinDir, execDetail);

    char chipHex[16];
    snprintf(chipHex, sizeof(chipHex), "0x%08x", kgslChipId);

    LOGI("KGSL=%s chip_id=%s (%s) mmu=%d | Vulkan=%s (%s %s) | EGL=%s (%s) | execve_private_dir=%s (%s)",
         kgslAvailable ? "PASS" : "FAIL",
         chipHex,
         kgslGpuName.c_str(),
         kgslMmuEnabled ? 1 : 0,
         vulkanAvailable ? "PASS" : "FAIL",
         vulkanDeviceName.c_str(),
         vulkanApiVersion.c_str(),
         eglAvailable ? "PASS" : "FAIL",
         glRenderer.c_str(),
         execPassed ? "PASS" : "FAIL",
         execDetail.c_str());

    std::ostringstream js;
    js << "{"
       << "\"kgslAvailable\":" << (kgslAvailable ? "true" : "false") << ","
       << "\"kgslChipIdHex\":\"" << chipHex << "\","
       << "\"kgslGpuName\":\"" << jsonEscape(kgslGpuName) << "\","
       << "\"kgslMmuEnabled\":" << (kgslMmuEnabled ? "true" : "false") << ","
       << "\"kgslGmemBytes\":" << kgslGmemBytes << ","
       << "\"kgslError\":\"" << jsonEscape(kgslError) << "\","
       << "\"ashmemAvailable\":" << (ashmemAvailable ? "true" : "false") << ","
       << "\"memfdAvailable\":" << (memfdAvailable ? "true" : "false") << ","
       << "\"pageSizeBytes\":" << pageSize << ","
       << "\"vulkanAvailable\":" << (vulkanAvailable ? "true" : "false") << ","
       << "\"vulkanDeviceName\":\"" << jsonEscape(vulkanDeviceName) << "\","
       << "\"vulkanApiVersion\":\"" << jsonEscape(vulkanApiVersion) << "\","
       << "\"vulkanVendorId\":" << vulkanVendorId << ","
       << "\"vulkanError\":\"" << jsonEscape(vulkanError) << "\","
       << "\"eglAvailable\":" << (eglAvailable ? "true" : "false") << ","
       << "\"glVendor\":\"" << jsonEscape(glVendor) << "\","
       << "\"glRenderer\":\"" << jsonEscape(glRenderer) << "\","
       << "\"glVersion\":\"" << jsonEscape(glVersion) << "\","
       << "\"isSoftwareRenderer\":" << (isSoftware ? "true" : "false") << ","
       << "\"privateExecPassed\":" << (execPassed ? "true" : "false") << ","
       << "\"privateExecDetail\":\"" << jsonEscape(execDetail) << "\""
       << "}";

    return env->NewStringUTF(js.str().c_str());
}
