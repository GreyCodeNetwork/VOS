/*
 * Vulkan loader wrapper for libvine_kumquat.so's gfxstream backend
 * (ANDROID_EMU_VK_LOADER_PATH).
 *
 * Linked with -lvulkan so Bionic dlsym() on this library falls through to
 * /system/lib64/libvulkan.so for all unhooked Vulkan core symbols (including
 * vkDestroyDescriptorSetLayout / vkDestroyPipelineLayout / vkCreateInstance).
 *
 * Some Android Vulkan drivers (e.g. Adreno 740 on ColorOS 17) report
 * external AHardwareBuffer support in vkGetPhysicalDeviceImageFormatProperties2
 * for formats such as VK_FORMAT_R8_UNORM and VK_FORMAT_B8G8R8A8_UNORM, yet
 * fail vkAllocateMemory(VkExportMemoryAllocateInfo(ANDROID_HARDWARE_BUFFER))
 * with VK_ERROR_OUT_OF_HOST_MEMORY; older Adreno drivers (e.g. Adreno 630)
 * also dereference a NULL AHardwareBuffer inside vkAllocateMemory on formats
 * missing from their internal QCT->AHB table, and lack vkQueueSubmit2.
 * This shim allocates supported AHardwareBuffers directly and imports them via
 * VkImportAndroidHardwareBufferInfoANDROID, masks unsupported formats from
 * external AHB usage, and emulates vkQueueSubmit2 / vkQueueSubmit2KHR over
 * vkQueueSubmit when the device driver returns NULL.
 */
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>
#include <android/hardware_buffer.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

enum { SLOT_EMPTY = 0, SLOT_USED = 1, SLOT_TOMB = 2 };

#define IMG_CAP 32768u
#define MEM_CAP 32768u
#define EXT_FMT_CAP 32

typedef struct {
    uint64_t dev;
    uint64_t img;
    VkFormat fmt;
    uint32_t w;
    uint32_t h;
    uint8_t state;
} ImgSlot;

typedef struct {
    uint64_t dev;
    uint64_t mem;
    AHardwareBuffer *ahb;
    uint8_t state;
} MemSlot;

static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static void *g_vk = NULL;
static int g_vk_ready = 0;

static ImgSlot g_imgs[IMG_CAP];
static MemSlot g_mems[MEM_CAP];
static uint64_t g_ahb_ok_std = 0;
static uint64_t g_ahb_bad_std = 0;
static struct {
    VkFormat fmt;
    int8_t ok;
} g_ahb_ext_cache[EXT_FMT_CAP];
static int g_n_ahb_ext = 0;

static PFN_vkGetInstanceProcAddr real_gipa = NULL;
static PFN_vkGetPhysicalDeviceImageFormatProperties2 real_gpifp2 = NULL;
static PFN_vkGetPhysicalDeviceImageFormatProperties2 real_gpifp2_khr = NULL;
static PFN_vkGetDeviceProcAddr real_gdpa = NULL;
static PFN_vkCreateDevice real_cd = NULL;
static PFN_vkCreateImage real_ci = NULL;
static PFN_vkDestroyImage real_di = NULL;
static PFN_vkAllocateMemory real_am = NULL;
static PFN_vkFreeMemory real_fm = NULL;
static PFN_vkGetMemoryAndroidHardwareBufferANDROID real_gahb = NULL;
static PFN_vkGetAndroidHardwareBufferPropertiesANDROID real_gahbp = NULL;
static PFN_vkCmdBlitImage real_blit = NULL;
static PFN_vkCmdBlitImage2 real_blit2 = NULL;
static PFN_vkCmdBlitImage2 real_blit2_khr = NULL;

static uint32_t hash_pair(uint64_t a, uint64_t b, uint32_t mask) {
    uint64_t x = a ^ (b * 0x9e3779b97f4a7c15ULL);
    x = (x ^ (x >> 30)) * 0xbf58476d1ce4e5b9ULL;
    x = (x ^ (x >> 27)) * 0x94d049bb133111ebULL;
    return (uint32_t)((x ^ (x >> 31)) & mask);
}

/*
 * libnb_vk.so (scripts/nb_vk.c) beside this library: the phone's libvulkan.so, plus the Vulkan 1.2 and
 * 1.3 functions that older drivers lack. Without it, the phone's own.
 */
static void *open_vk(void) {
    Dl_info self;
    if (dladdr((void *)open_vk, &self) && self.dli_fname) {
        const char *slash = strrchr(self.dli_fname, '/');
        char path[1024];
        size_t dir = slash ? (size_t)(slash - self.dli_fname) + 1 : 0;
        if (dir && dir + sizeof "libnb_vk.so" <= sizeof path) {
            memcpy(path, self.dli_fname, dir);
            memcpy(path + dir, "libnb_vk.so", sizeof "libnb_vk.so");
            void *lib = dlopen(path, RTLD_NOW | RTLD_LOCAL);
            if (lib) return lib;
        }
    }
    return dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
}

static void ensure_vk(void) {
    if (__atomic_load_n(&g_vk_ready, __ATOMIC_ACQUIRE)) return;
    pthread_mutex_lock(&g_mu);
    if (!g_vk) {
        g_vk = open_vk();
        if (g_vk) {
            real_gipa = (PFN_vkGetInstanceProcAddr)dlsym(g_vk, "vkGetInstanceProcAddr");
            real_gpifp2 = (PFN_vkGetPhysicalDeviceImageFormatProperties2)dlsym(
                g_vk, "vkGetPhysicalDeviceImageFormatProperties2");
            real_gpifp2_khr = (PFN_vkGetPhysicalDeviceImageFormatProperties2)dlsym(
                g_vk, "vkGetPhysicalDeviceImageFormatProperties2KHR");
            real_gdpa = (PFN_vkGetDeviceProcAddr)dlsym(g_vk, "vkGetDeviceProcAddr");
            real_cd = (PFN_vkCreateDevice)dlsym(g_vk, "vkCreateDevice");
            real_ci = (PFN_vkCreateImage)dlsym(g_vk, "vkCreateImage");
            real_di = (PFN_vkDestroyImage)dlsym(g_vk, "vkDestroyImage");
            real_am = (PFN_vkAllocateMemory)dlsym(g_vk, "vkAllocateMemory");
            real_fm = (PFN_vkFreeMemory)dlsym(g_vk, "vkFreeMemory");
            real_gahb = (PFN_vkGetMemoryAndroidHardwareBufferANDROID)dlsym(
                g_vk, "vkGetMemoryAndroidHardwareBufferANDROID");
            real_gahbp = (PFN_vkGetAndroidHardwareBufferPropertiesANDROID)dlsym(
                g_vk, "vkGetAndroidHardwareBufferPropertiesANDROID");
            __atomic_store_n(&g_vk_ready, 1, __ATOMIC_RELEASE);
        }
    }
    pthread_mutex_unlock(&g_mu);
}

static uint32_t vk_to_ahb_fmt(VkFormat fmt) {
    switch (fmt) {
        case VK_FORMAT_R8_UNORM: return 0x38; /* AHARDWAREBUFFER_FORMAT_R8_UNORM */
        case VK_FORMAT_R8G8B8A8_UNORM:
        case VK_FORMAT_R8G8B8A8_SRGB: return AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
        case VK_FORMAT_R8G8B8_UNORM:
        case VK_FORMAT_R8G8B8_SRGB: return AHARDWAREBUFFER_FORMAT_R8G8B8_UNORM;
        case VK_FORMAT_R5G6B5_UNORM_PACK16: return AHARDWAREBUFFER_FORMAT_R5G6B5_UNORM;
        case VK_FORMAT_B8G8R8A8_UNORM:
        case VK_FORMAT_B8G8R8A8_SRGB: return 5; /* HAL_PIXEL_FORMAT_BGRA_8888 */
        case VK_FORMAT_R16G16B16A16_SFLOAT: return AHARDWAREBUFFER_FORMAT_R16G16B16A16_FLOAT;
        case VK_FORMAT_A2B10G10R10_UNORM_PACK32: return AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM;
        case VK_FORMAT_D16_UNORM: return AHARDWAREBUFFER_FORMAT_D16_UNORM;
        case VK_FORMAT_X8_D24_UNORM_PACK32: return AHARDWAREBUFFER_FORMAT_D24_UNORM;
        case VK_FORMAT_D24_UNORM_S8_UINT: return AHARDWAREBUFFER_FORMAT_D24_UNORM_S8_UINT;
        case VK_FORMAT_D32_SFLOAT: return AHARDWAREBUFFER_FORMAT_D32_FLOAT;
        case VK_FORMAT_D32_SFLOAT_S8_UINT: return AHARDWAREBUFFER_FORMAT_D32_FLOAT_S8_UINT;
        case VK_FORMAT_S8_UINT: return AHARDWAREBUFFER_FORMAT_S8_UINT;
        /* NOTE: Do NOT map 3-plane G8_B8_R8_3PLANE_420_UNORM to Y8Cb8Cr8_420 (2-plane NV12 on
         * Adreno): binding a 2-plane AHB to a 3-plane VkImage leaves Plane 2 NULL and crashes
         * vulkan.adreno.so inside vkCmdCopyBufferToImage/vkCmdCopyImageToBuffer! */
        case VK_FORMAT_G8_B8R8_2PLANE_420_UNORM: return AHARDWAREBUFFER_FORMAT_Y8Cb8Cr8_420;
        case VK_FORMAT_G10X6_B10X6R10X6_2PLANE_420_UNORM_3PACK16: return 0x36; /* P010 */
        default: return 0;
    }
}

static void img_put(uint64_t dev, uint64_t img, VkFormat fmt, uint32_t w, uint32_t h) {
    uint32_t mask = IMG_CAP - 1u;
    uint32_t idx = hash_pair(dev, img, mask);
    int tomb = -1;
    pthread_mutex_lock(&g_mu);
    for (uint32_t n = 0; n < IMG_CAP; n++) {
        uint32_t i = (idx + n) & mask;
        uint8_t st = g_imgs[i].state;
        if (st == SLOT_USED && g_imgs[i].dev == dev && g_imgs[i].img == img) {
            g_imgs[i].fmt = fmt;
            g_imgs[i].w = w;
            g_imgs[i].h = h;
            pthread_mutex_unlock(&g_mu);
            return;
        }
        if (st == SLOT_TOMB && tomb < 0) tomb = (int)i;
        if (st == SLOT_EMPTY) {
            uint32_t dst = tomb >= 0 ? (uint32_t)tomb : i;
            g_imgs[dst] = (ImgSlot){dev, img, fmt, w, h, SLOT_USED};
            pthread_mutex_unlock(&g_mu);
            return;
        }
    }
    if (tomb >= 0) g_imgs[tomb] = (ImgSlot){dev, img, fmt, w, h, SLOT_USED};
    pthread_mutex_unlock(&g_mu);
}

static int img_get_locked(uint64_t dev, uint64_t img, ImgSlot *out) {
    uint32_t mask = IMG_CAP - 1u;
    uint32_t idx = hash_pair(dev, img, mask);
    for (uint32_t n = 0; n < IMG_CAP; n++) {
        uint32_t i = (idx + n) & mask;
        uint8_t st = g_imgs[i].state;
        if (st == SLOT_EMPTY) return 0;
        if (st == SLOT_USED && g_imgs[i].dev == dev && g_imgs[i].img == img) {
            *out = g_imgs[i];
            return 1;
        }
    }
    return 0;
}

static void img_del(uint64_t dev, uint64_t img) {
    uint32_t mask = IMG_CAP - 1u;
    uint32_t idx = hash_pair(dev, img, mask);
    pthread_mutex_lock(&g_mu);
    for (uint32_t n = 0; n < IMG_CAP; n++) {
        uint32_t i = (idx + n) & mask;
        uint8_t st = g_imgs[i].state;
        if (st == SLOT_EMPTY) break;
        if (st == SLOT_USED && g_imgs[i].dev == dev && g_imgs[i].img == img) {
            g_imgs[i].state = SLOT_TOMB;
            break;
        }
    }
    pthread_mutex_unlock(&g_mu);
}

static int mem_put(uint64_t dev, uint64_t mem, AHardwareBuffer *ahb) {
    uint32_t mask = MEM_CAP - 1u;
    uint32_t idx = hash_pair(dev, mem, mask);
    int tomb = -1;
    pthread_mutex_lock(&g_mu);
    for (uint32_t n = 0; n < MEM_CAP; n++) {
        uint32_t i = (idx + n) & mask;
        uint8_t st = g_mems[i].state;
        if (st == SLOT_USED && g_mems[i].dev == dev && g_mems[i].mem == mem) {
            if (g_mems[i].ahb) AHardwareBuffer_release(g_mems[i].ahb);
            g_mems[i].ahb = ahb;
            pthread_mutex_unlock(&g_mu);
            return 1;
        }
        if (st == SLOT_TOMB && tomb < 0) tomb = (int)i;
        if (st == SLOT_EMPTY) {
            uint32_t dst = tomb >= 0 ? (uint32_t)tomb : i;
            g_mems[dst] = (MemSlot){dev, mem, ahb, SLOT_USED};
            pthread_mutex_unlock(&g_mu);
            return 1;
        }
    }
    if (tomb >= 0) {
        g_mems[tomb] = (MemSlot){dev, mem, ahb, SLOT_USED};
        pthread_mutex_unlock(&g_mu);
        return 1;
    }
    pthread_mutex_unlock(&g_mu);
    return 0;
}

static AHardwareBuffer *mem_acquire(uint64_t dev, uint64_t mem) {
    uint32_t mask = MEM_CAP - 1u;
    uint32_t idx = hash_pair(dev, mem, mask);
    AHardwareBuffer *ahb = NULL;
    pthread_mutex_lock(&g_mu);
    for (uint32_t n = 0; n < MEM_CAP; n++) {
        uint32_t i = (idx + n) & mask;
        uint8_t st = g_mems[i].state;
        if (st == SLOT_EMPTY) break;
        if (st == SLOT_USED && g_mems[i].dev == dev && g_mems[i].mem == mem) {
            ahb = g_mems[i].ahb;
            if (ahb) AHardwareBuffer_acquire(ahb);
            break;
        }
    }
    pthread_mutex_unlock(&g_mu);
    return ahb;
}

static void mem_del(uint64_t dev, uint64_t mem) {
    uint32_t mask = MEM_CAP - 1u;
    uint32_t idx = hash_pair(dev, mem, mask);
    AHardwareBuffer *ahb = NULL;
    pthread_mutex_lock(&g_mu);
    for (uint32_t n = 0; n < MEM_CAP; n++) {
        uint32_t i = (idx + n) & mask;
        uint8_t st = g_mems[i].state;
        if (st == SLOT_EMPTY) break;
        if (st == SLOT_USED && g_mems[i].dev == dev && g_mems[i].mem == mem) {
            ahb = g_mems[i].ahb;
            g_mems[i].ahb = NULL;
            g_mems[i].state = SLOT_TOMB;
            break;
        }
    }
    pthread_mutex_unlock(&g_mu);
    if (ahb) AHardwareBuffer_release(ahb);
}

static int ahb_alloc_any_usage(uint32_t w, uint32_t h, uint32_t ahb_fmt, AHardwareBuffer **out) {
    static const uint64_t usages[] = {
        AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER,
        AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE,
        AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER,
    };
    for (size_t i = 0; i < sizeof(usages) / sizeof(usages[0]); i++) {
        AHardwareBuffer_Desc desc = {w, h, 1, ahb_fmt, usages[i], 0, 0, 0};
        *out = NULL;
        if (AHardwareBuffer_allocate(&desc, out) == 0 && *out) return 1;
    }
    return 0;
}

/*
 * Check once per VkFormat whether this host's gralloc can actually allocate an
 * AHardwareBuffer for it. Older drivers (e.g. Adreno 630 on SDM845) report
 * AHB export support in vkGetPhysicalDeviceImageFormatProperties2 and then
 * SIGSEGV inside RefBase::decStrong(NULL) if AHardwareBuffer_allocate fails
 * inside vkAllocateMemory(VkExportMemoryAllocateInfo).
 */
static int ahb_fmt_supported(VkFormat fmt) {
    /* Multi-planar YUV formats use hardware Venus/tiled layouts in Qualcomm AHB
     * that diverge from linear VkImage uploads in gfxstream, causing green/striped
     * video and camera frames. Keep them as plain non-external VkImages. */
    if (fmt == VK_FORMAT_G8_B8_R8_3PLANE_420_UNORM ||
        fmt == VK_FORMAT_G8_B8R8_2PLANE_420_UNORM ||
        fmt == VK_FORMAT_G10X6_B10X6R10X6_2PLANE_420_UNORM_3PACK16) {
        return 0;
    }

    pthread_mutex_lock(&g_mu);
    if ((uint32_t)fmt < 64u) {
        uint64_t bit = 1ULL << (uint32_t)fmt;
        if (g_ahb_ok_std & bit) { pthread_mutex_unlock(&g_mu); return 1; }
        if (g_ahb_bad_std & bit) { pthread_mutex_unlock(&g_mu); return 0; }
    } else {
        for (int i = 0; i < g_n_ahb_ext; i++) {
            if (g_ahb_ext_cache[i].fmt == fmt) {
                int ok = g_ahb_ext_cache[i].ok;
                pthread_mutex_unlock(&g_mu);
                return ok;
            }
        }
    }
    pthread_mutex_unlock(&g_mu);

    uint32_t ahb_fmt = vk_to_ahb_fmt(fmt);
    int ok = 0;
    if (ahb_fmt != 0) {
        AHardwareBuffer *probe = NULL;
        ok = ahb_alloc_any_usage(4, 4, ahb_fmt, &probe);
        if (probe) AHardwareBuffer_release(probe);
    }

    pthread_mutex_lock(&g_mu);
    if ((uint32_t)fmt < 64u) {
        uint64_t bit = 1ULL << (uint32_t)fmt;
        if (ok) g_ahb_ok_std |= bit;
        else g_ahb_bad_std |= bit;
    } else {
        int found = 0;
        for (int i = 0; i < g_n_ahb_ext; i++) {
            if (g_ahb_ext_cache[i].fmt == fmt) { found = 1; break; }
        }
        if (!found && g_n_ahb_ext < EXT_FMT_CAP) {
            g_ahb_ext_cache[g_n_ahb_ext].fmt = fmt;
            g_ahb_ext_cache[g_n_ahb_ext].ok = (int8_t)ok;
            g_n_ahb_ext++;
        }
    }
    pthread_mutex_unlock(&g_mu);
    return ok;
}

static VkResult alloc_via_ahb_import(
        VkDevice dev, const ImgSlot *info, VkImage ded_image,
        const VkAllocationCallbacks *alloc, VkDeviceMemory *out) {
    PFN_vkGetAndroidHardwareBufferPropertiesANDROID gahbp = real_gahbp;
    if (!gahbp && real_gdpa && dev) {
        gahbp = (PFN_vkGetAndroidHardwareBufferPropertiesANDROID)
            real_gdpa(dev, "vkGetAndroidHardwareBufferPropertiesANDROID");
        if (gahbp) real_gahbp = gahbp;
    }
    if (!gahbp) return VK_ERROR_EXTENSION_NOT_PRESENT;

    uint32_t ahb_fmt = vk_to_ahb_fmt(info->fmt);
    if (!ahb_fmt) return VK_ERROR_FORMAT_NOT_SUPPORTED;

    AHardwareBuffer *ahb = NULL;
    if (!ahb_alloc_any_usage(info->w ? info->w : 1, info->h ? info->h : 1, ahb_fmt, &ahb)) {
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }

    VkAndroidHardwareBufferPropertiesANDROID ahbp = {
        VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID, NULL, 0, 0
    };
    if (gahbp(dev, ahb, &ahbp) != VK_SUCCESS || ahbp.memoryTypeBits == 0) {
        AHardwareBuffer_release(ahb);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }

    VkMemoryDedicatedAllocateInfo new_ded = {
        VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, NULL, ded_image, VK_NULL_HANDLE
    };
    VkImportAndroidHardwareBufferInfoANDROID imp = {
        VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID, &new_ded, ahb
    };
    VkMemoryAllocateInfo mai = {
        VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &imp,
        ahbp.allocationSize, (uint32_t)__builtin_ctz(ahbp.memoryTypeBits)
    };
    VkResult r = real_am(dev, &mai, alloc, out);
    if (r == VK_SUCCESS) {
        if (!mem_put((uint64_t)(uintptr_t)dev, (uint64_t)(uintptr_t)*out, ahb)) {
            AHardwareBuffer_release(ahb);
        }
        return VK_SUCCESS;
    }
    AHardwareBuffer_release(ahb);
    return r;
}

static VkResult filter_gpifp2(
        PFN_vkGetPhysicalDeviceImageFormatProperties2 real_fn,
        VkPhysicalDevice pd,
        const VkPhysicalDeviceImageFormatInfo2 *info,
        VkImageFormatProperties2 *props) {
    if (!real_fn) return VK_ERROR_INITIALIZATION_FAILED;
    VkResult r = real_fn(pd, info, props);
    if (r == VK_SUCCESS && info && props && !ahb_fmt_supported(info->format)) {
        const VkPhysicalDeviceExternalImageFormatInfo *ext_in = NULL;
        for (const VkBaseInStructure *p = (const VkBaseInStructure *)info->pNext; p; p = p->pNext) {
            if (p->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO) {
                ext_in = (const VkPhysicalDeviceExternalImageFormatInfo *)p;
                break;
            }
        }
        if (ext_in && (ext_in->handleType & VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID)) {
            for (VkBaseOutStructure *p = (VkBaseOutStructure *)props->pNext; p; p = p->pNext) {
                if (p->sType == VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES) {
                    VkExternalImageFormatProperties *ep = (VkExternalImageFormatProperties *)p;
                    ep->externalMemoryProperties.externalMemoryFeatures = 0;
                    ep->externalMemoryProperties.exportFromImportedHandleTypes = 0;
                    ep->externalMemoryProperties.compatibleHandleTypes = 0;
                }
            }
        }
    }
    return r;
}

__attribute__((visibility("default")))
VKAPI_ATTR VkResult VKAPI_CALL shim_vkGetPhysicalDeviceImageFormatProperties2(
        VkPhysicalDevice pd, const VkPhysicalDeviceImageFormatInfo2 *info, VkImageFormatProperties2 *props) {
    if (!real_gpifp2) ensure_vk();
    return filter_gpifp2(real_gpifp2, pd, info, props);
}

__attribute__((visibility("default")))
VKAPI_ATTR VkResult VKAPI_CALL shim_vkGetPhysicalDeviceImageFormatProperties2KHR(
        VkPhysicalDevice pd, const VkPhysicalDeviceImageFormatInfo2 *info, VkImageFormatProperties2 *props) {
    if (!real_gpifp2_khr) ensure_vk();
    return filter_gpifp2(real_gpifp2_khr ? real_gpifp2_khr : real_gpifp2, pd, info, props);
}

__attribute__((visibility("default")))
VKAPI_ATTR VkResult VKAPI_CALL vkCreateImage(
        VkDevice dev, const VkImageCreateInfo *ci,
        const VkAllocationCallbacks *alloc, VkImage *out) {
    if (!real_ci) ensure_vk();
    if (!real_ci) return VK_ERROR_INITIALIZATION_FAILED;
    VkImageCreateInfo local_ci;
    const VkImageCreateInfo *use_ci = ci;
    if (ci && ci->pNext && !ahb_fmt_supported(ci->format)) {
        /* Strip VkExternalMemoryImageCreateInfo so the driver creates a normal VkImage
         * when this host cannot back the format with an AHardwareBuffer. */
        const VkBaseInStructure *p = (const VkBaseInStructure *)ci->pNext;
        while (p && p->sType == VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO) {
            p = p->pNext;
        }
        if (p != ci->pNext) {
            local_ci = *ci;
            local_ci.pNext = p;
            use_ci = &local_ci;
        }
    }
    VkResult r = real_ci(dev, use_ci, alloc, out);
    if (r == VK_SUCCESS && ci && out) {
        img_put((uint64_t)(uintptr_t)dev, (uint64_t)(uintptr_t)*out,
                ci->format, ci->extent.width, ci->extent.height);
    }
    return r;
}

__attribute__((visibility("default")))
VKAPI_ATTR void VKAPI_CALL vkDestroyImage(
        VkDevice dev, VkImage img, const VkAllocationCallbacks *alloc) {
    if (!real_di) ensure_vk();
    if (img != VK_NULL_HANDLE) img_del((uint64_t)(uintptr_t)dev, (uint64_t)(uintptr_t)img);
    if (real_di) real_di(dev, img, alloc);
}

__attribute__((visibility("default")))
VKAPI_ATTR VkResult VKAPI_CALL vkAllocateMemory(
        VkDevice dev, const VkMemoryAllocateInfo *ai,
        const VkAllocationCallbacks *alloc, VkDeviceMemory *out) {
    if (!real_am) ensure_vk();
    if (!real_am) return VK_ERROR_INITIALIZATION_FAILED;
    if (!ai || !out) return real_am(dev, ai, alloc, out);

    const VkExportMemoryAllocateInfo *exp = NULL;
    const VkMemoryDedicatedAllocateInfo *ded = NULL;
    for (const VkBaseInStructure *p = (const VkBaseInStructure *)ai->pNext; p; p = p->pNext) {
        if (p->sType == VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO)
            exp = (const VkExportMemoryAllocateInfo *)p;
        else if (p->sType == VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO)
            ded = (const VkMemoryDedicatedAllocateInfo *)p;
    }
    if (!exp || !(exp->handleTypes & VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID) ||
        !ded || ded->image == VK_NULL_HANDLE) {
        return real_am(dev, ai, alloc, out);
    }

    ImgSlot info = {0};
    int found = 0;
    pthread_mutex_lock(&g_mu);
    found = img_get_locked((uint64_t)(uintptr_t)dev, (uint64_t)(uintptr_t)ded->image, &info);
    pthread_mutex_unlock(&g_mu);

    if (!found) {
        return real_am(dev, ai, alloc, out);
    }

    if (!ahb_fmt_supported(info.fmt)) {
        /* Allocate normal non-exported VkDeviceMemory (strip VkExportMemoryAllocateInfo)
         * matching our stripped non-external VkImage. Never pass AHB export for an
         * unsupported format into Adreno's vkAllocateMemory or it may SIGSEGV. */
        VkMemoryAllocateInfo plain_ai = *ai;
        const VkBaseInStructure *p = (const VkBaseInStructure *)ai->pNext;
        while (p && p->sType == VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO) {
            p = p->pNext;
        }
        VkMemoryDedicatedAllocateInfo plain_ded = {
            VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, NULL, ded->image, ded->buffer
        };
        if (p == ai->pNext && p != NULL) {
            plain_ai.pNext = &plain_ded;
        } else {
            plain_ai.pNext = p;
        }
        return real_am(dev, &plain_ai, alloc, out);
    }

    /* Allocate the AHardwareBuffer ourselves and import it instead of calling the
     * driver's AHB export path, which crashes on Adreno 630 for formats missing from
     * its internal QCT->AHB table (e.g. BGRA_8888, NV12, P010). */
    return alloc_via_ahb_import(dev, &info, ded->image, alloc, out);
}

__attribute__((visibility("default")))
VKAPI_ATTR void VKAPI_CALL vkFreeMemory(
        VkDevice dev, VkDeviceMemory mem, const VkAllocationCallbacks *alloc) {
    if (!real_fm) ensure_vk();
    if (mem != VK_NULL_HANDLE) mem_del((uint64_t)(uintptr_t)dev, (uint64_t)(uintptr_t)mem);
    if (real_fm) real_fm(dev, mem, alloc);
}

__attribute__((visibility("default")))
VKAPI_ATTR VkResult VKAPI_CALL vkGetMemoryAndroidHardwareBufferANDROID(
        VkDevice dev, const VkMemoryGetAndroidHardwareBufferInfoANDROID *info,
        struct AHardwareBuffer **out) {
    if (!real_gahb) ensure_vk();
    if (info && out) {
        AHardwareBuffer *ahb = mem_acquire((uint64_t)(uintptr_t)dev, (uint64_t)(uintptr_t)info->memory);
        if (ahb) {
            *out = ahb;
            return VK_SUCCESS;
        }
    }
    PFN_vkGetMemoryAndroidHardwareBufferANDROID gahb = real_gahb;
    if (!gahb && real_gdpa && dev) {
        gahb = (PFN_vkGetMemoryAndroidHardwareBufferANDROID)
            real_gdpa(dev, "vkGetMemoryAndroidHardwareBufferANDROID");
        if (gahb) real_gahb = gahb;
    }
    return gahb ? gahb(dev, info, out) : VK_ERROR_EXTENSION_NOT_PRESENT;
}

static PFN_vkQueueSubmit real_qs = NULL;
static PFN_vkQueueSubmit2 real_qs2 = NULL;
static PFN_vkQueueSubmit2 real_qs2_khr = NULL;

static VkPipelineStageFlags map_stage2_to_vk1(VkPipelineStageFlags2 s) {
    VkPipelineStageFlags out = (VkPipelineStageFlags)(s & 0x0001FFFFULL);
    if (s & (VK_PIPELINE_STAGE_2_COPY_BIT | VK_PIPELINE_STAGE_2_RESOLVE_BIT |
             VK_PIPELINE_STAGE_2_BLIT_BIT | VK_PIPELINE_STAGE_2_CLEAR_BIT))
        out |= VK_PIPELINE_STAGE_TRANSFER_BIT;
    if (s & (VK_PIPELINE_STAGE_2_INDEX_INPUT_BIT |
             VK_PIPELINE_STAGE_2_VERTEX_ATTRIBUTE_INPUT_BIT))
        out |= VK_PIPELINE_STAGE_VERTEX_INPUT_BIT;
    if (s & VK_PIPELINE_STAGE_2_PRE_RASTERIZATION_SHADERS_BIT)
        out |= VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT;
    if ((s & ~0x0001FFFFULL) && !out)
        out = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
    if (!out)
        out = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
    return out;
}

/*
 * Droidmony-inspired: clamp zero-width/height blit regions to 1 (or drop invalid
 * non-zero empty regions) so mipmap chains halved to 0 do not hang the GPU.
 */
static int vos_fix_blit_offsets(VkOffset3D *o) {
    if (o[0].x == o[1].x) {
        if (o[0].x != 0) return 0;
        o[1].x = 1;
    }
    if (o[0].y == o[1].y) {
        if (o[0].y != 0) return 0;
        o[1].y = 1;
    }
    return 1;
}

static VKAPI_ATTR void VKAPI_CALL shim_vkCmdBlitImage(
        VkCommandBuffer cmd, VkImage src, VkImageLayout srcLayout,
        VkImage dst, VkImageLayout dstLayout,
        uint32_t regionCount, const VkImageBlit *pRegions, VkFilter filter) {
    if (!real_blit || !pRegions) return;
    int has_thin = 0;
    for (uint32_t i = 0; i < regionCount; i++) {
        if (pRegions[i].srcOffsets[0].x == pRegions[i].srcOffsets[1].x ||
            pRegions[i].srcOffsets[0].y == pRegions[i].srcOffsets[1].y ||
            pRegions[i].dstOffsets[0].x == pRegions[i].dstOffsets[1].x ||
            pRegions[i].dstOffsets[0].y == pRegions[i].dstOffsets[1].y) {
            has_thin = 1;
            break;
        }
    }
    if (!has_thin) {
        real_blit(cmd, src, srcLayout, dst, dstLayout, regionCount, pRegions, filter);
        return;
    }
    for (uint32_t i = 0; i < regionCount; i++) {
        VkImageBlit r = pRegions[i];
        if (vos_fix_blit_offsets(r.srcOffsets) && vos_fix_blit_offsets(r.dstOffsets)) {
            real_blit(cmd, src, srcLayout, dst, dstLayout, 1, &r, filter);
        }
    }
}

static void shim_blit2_impl(PFN_vkCmdBlitImage2 fn, VkCommandBuffer cmd, const VkBlitImageInfo2 *info) {
    if (!fn || !info || !info->pRegions) return;
    int has_thin = 0;
    for (uint32_t i = 0; i < info->regionCount; i++) {
        if (info->pRegions[i].srcOffsets[0].x == info->pRegions[i].srcOffsets[1].x ||
            info->pRegions[i].srcOffsets[0].y == info->pRegions[i].srcOffsets[1].y ||
            info->pRegions[i].dstOffsets[0].x == info->pRegions[i].dstOffsets[1].x ||
            info->pRegions[i].dstOffsets[0].y == info->pRegions[i].dstOffsets[1].y) {
            has_thin = 1;
            break;
        }
    }
    if (!has_thin) {
        fn(cmd, info);
        return;
    }
    for (uint32_t i = 0; i < info->regionCount; i++) {
        VkImageBlit2 r = info->pRegions[i];
        VkBlitImageInfo2 single = *info;
        single.regionCount = 1;
        single.pRegions = &r;
        if (vos_fix_blit_offsets(r.srcOffsets) && vos_fix_blit_offsets(r.dstOffsets)) {
            fn(cmd, &single);
        }
    }
}

static VKAPI_ATTR void VKAPI_CALL shim_vkCmdBlitImage2(
        VkCommandBuffer cmd, const VkBlitImageInfo2 *info) {
    shim_blit2_impl(real_blit2 ? real_blit2 : real_blit2_khr, cmd, info);
}

static VKAPI_ATTR void VKAPI_CALL shim_vkCmdBlitImage2KHR(
        VkCommandBuffer cmd, const VkBlitImageInfo2 *info) {
    shim_blit2_impl(real_blit2_khr ? real_blit2_khr : real_blit2, cmd, info);
}

__attribute__((visibility("default")))
VKAPI_ATTR VkResult VKAPI_CALL vkQueueSubmit2(
        VkQueue queue, uint32_t submitCount, const VkSubmitInfo2 *pSubmits, VkFence fence);

__attribute__((visibility("default")))
VKAPI_ATTR VkResult VKAPI_CALL vkQueueSubmit2KHR(
        VkQueue queue, uint32_t submitCount, const VkSubmitInfo2 *pSubmits, VkFence fence);

__attribute__((visibility("default")))
VKAPI_ATTR VkResult VKAPI_CALL shim_vkQueueSubmit2(
        VkQueue queue, uint32_t submitCount, const VkSubmitInfo2 *pSubmits, VkFence fence) {
    if (real_qs2) return real_qs2(queue, submitCount, pSubmits, fence);
    if (real_qs2_khr) return real_qs2_khr(queue, submitCount, pSubmits, fence);
    if (!real_qs) return VK_ERROR_EXTENSION_NOT_PRESENT;
    if (submitCount == 0 || !pSubmits) return real_qs(queue, submitCount, NULL, fence);

    VkSubmitInfo stack_si[8];
    VkProtectedSubmitInfo stack_psi[8];
    VkTimelineSemaphoreSubmitInfo stack_tssi[8];
    VkSubmitInfo *sis = submitCount <= 8
            ? stack_si : (VkSubmitInfo *)calloc(submitCount, sizeof(VkSubmitInfo));
    VkProtectedSubmitInfo *psis = submitCount <= 8
            ? stack_psi : (VkProtectedSubmitInfo *)calloc(submitCount, sizeof(VkProtectedSubmitInfo));
    VkTimelineSemaphoreSubmitInfo *tssis = submitCount <= 8
            ? stack_tssi : (VkTimelineSemaphoreSubmitInfo *)calloc(submitCount, sizeof(VkTimelineSemaphoreSubmitInfo));
    if (!sis || !psis || !tssis) {
        if (sis != stack_si) free(sis);
        if (psis != stack_psi) free(psis);
        if (tssis != stack_tssi) free(tssis);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }

    uint32_t total_waits = 0, total_cbs = 0, total_sigs = 0;
    for (uint32_t i = 0; i < submitCount; i++) {
        total_waits += pSubmits[i].waitSemaphoreInfoCount;
        total_cbs += pSubmits[i].commandBufferInfoCount;
        total_sigs += pSubmits[i].signalSemaphoreInfoCount;
    }

    VkSemaphore *w_sems = total_waits ? (VkSemaphore *)malloc(total_waits * sizeof(VkSemaphore)) : NULL;
    VkPipelineStageFlags *w_stages = total_waits ? (VkPipelineStageFlags *)malloc(total_waits * sizeof(VkPipelineStageFlags)) : NULL;
    uint64_t *w_vals = total_waits ? (uint64_t *)malloc(total_waits * sizeof(uint64_t)) : NULL;
    VkCommandBuffer *cbs = total_cbs ? (VkCommandBuffer *)malloc(total_cbs * sizeof(VkCommandBuffer)) : NULL;
    VkSemaphore *s_sems = total_sigs ? (VkSemaphore *)malloc(total_sigs * sizeof(VkSemaphore)) : NULL;
    uint64_t *s_vals = total_sigs ? (uint64_t *)malloc(total_sigs * sizeof(uint64_t)) : NULL;

    if ((total_waits && (!w_sems || !w_stages || !w_vals)) ||
        (total_cbs && !cbs) ||
        (total_sigs && (!s_sems || !s_vals))) {
        free(w_sems); free(w_stages); free(w_vals); free(cbs); free(s_sems); free(s_vals);
        if (sis != stack_si) free(sis);
        if (psis != stack_psi) free(psis);
        if (tssis != stack_tssi) free(tssis);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }

    uint32_t wi = 0, ci = 0, si = 0;
    for (uint32_t i = 0; i < submitCount; i++) {
        const VkSubmitInfo2 *s2 = &pSubmits[i];
        const void *pnext = s2->pNext;
        int has_timeline = 0;
        uint32_t w_base = wi, c_base = ci, s_base = si;

        for (uint32_t j = 0; j < s2->waitSemaphoreInfoCount; j++) {
            w_sems[wi] = s2->pWaitSemaphoreInfos[j].semaphore;
            w_stages[wi] = map_stage2_to_vk1(s2->pWaitSemaphoreInfos[j].stageMask);
            w_vals[wi] = s2->pWaitSemaphoreInfos[j].value;
            if (w_vals[wi] != 0) has_timeline = 1;
            wi++;
        }
        for (uint32_t j = 0; j < s2->commandBufferInfoCount; j++) {
            cbs[ci++] = s2->pCommandBufferInfos[j].commandBuffer;
        }
        for (uint32_t j = 0; j < s2->signalSemaphoreInfoCount; j++) {
            s_sems[si] = s2->pSignalSemaphoreInfos[j].semaphore;
            s_vals[si] = s2->pSignalSemaphoreInfos[j].value;
            if (s_vals[si] != 0) has_timeline = 1;
            si++;
        }

        if (has_timeline) {
            tssis[i].sType = VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO;
            tssis[i].pNext = pnext;
            tssis[i].waitSemaphoreValueCount = s2->waitSemaphoreInfoCount;
            tssis[i].pWaitSemaphoreValues = s2->waitSemaphoreInfoCount ? &w_vals[w_base] : NULL;
            tssis[i].signalSemaphoreValueCount = s2->signalSemaphoreInfoCount;
            tssis[i].pSignalSemaphoreValues = s2->signalSemaphoreInfoCount ? &s_vals[s_base] : NULL;
            pnext = &tssis[i];
        }
        if (s2->flags & VK_SUBMIT_PROTECTED_BIT) {
            psis[i].sType = VK_STRUCTURE_TYPE_PROTECTED_SUBMIT_INFO;
            psis[i].pNext = pnext;
            psis[i].protectedSubmit = VK_TRUE;
            pnext = &psis[i];
        }

        sis[i].sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        sis[i].pNext = pnext;
        sis[i].waitSemaphoreCount = s2->waitSemaphoreInfoCount;
        sis[i].pWaitSemaphores = s2->waitSemaphoreInfoCount ? &w_sems[w_base] : NULL;
        sis[i].pWaitDstStageMask = s2->waitSemaphoreInfoCount ? &w_stages[w_base] : NULL;
        sis[i].commandBufferCount = s2->commandBufferInfoCount;
        sis[i].pCommandBuffers = s2->commandBufferInfoCount ? &cbs[c_base] : NULL;
        sis[i].signalSemaphoreCount = s2->signalSemaphoreInfoCount;
        sis[i].pSignalSemaphores = s2->signalSemaphoreInfoCount ? &s_sems[s_base] : NULL;
    }

    VkResult r = real_qs(queue, submitCount, sis, fence);
    free(w_sems); free(w_stages); free(w_vals); free(cbs); free(s_sems); free(s_vals);
    if (sis != stack_si) free(sis);
    if (psis != stack_psi) free(psis);
    if (tssis != stack_tssi) free(tssis);
    return r;
}

__attribute__((visibility("default")))
VKAPI_ATTR VkResult VKAPI_CALL vkQueueSubmit2(
        VkQueue queue, uint32_t submitCount, const VkSubmitInfo2 *pSubmits, VkFence fence) {
    return shim_vkQueueSubmit2(queue, submitCount, pSubmits, fence);
}

__attribute__((visibility("default")))
VKAPI_ATTR VkResult VKAPI_CALL vkQueueSubmit2KHR(
        VkQueue queue, uint32_t submitCount, const VkSubmitInfo2 *pSubmits, VkFence fence) {
    return shim_vkQueueSubmit2(queue, submitCount, pSubmits, fence);
}

static PFN_vkVoidFunction wrap_fn(const char *name, PFN_vkVoidFunction fn, int is_dev) {
    if (!name) return fn;
    if (!strcmp(name, "vkQueueSubmit2")) {
        if (is_dev && fn) {
            if (!real_qs2) real_qs2 = (PFN_vkQueueSubmit2)fn;
            return fn;
        }
        return (PFN_vkVoidFunction)shim_vkQueueSubmit2;
    }
    if (!strcmp(name, "vkQueueSubmit2KHR")) {
        if (is_dev && fn) {
            if (!real_qs2_khr) real_qs2_khr = (PFN_vkQueueSubmit2)fn;
            return fn;
        }
        return (PFN_vkVoidFunction)shim_vkQueueSubmit2;
    }
    if (!fn) return fn;
    if (!strcmp(name, "vkQueueSubmit")) {
        if (!real_qs) real_qs = (PFN_vkQueueSubmit)fn;
        return fn;
    }
    if (!strcmp(name, "vkCreateImage")) {
        if (!real_ci) real_ci = (PFN_vkCreateImage)fn;
        return (PFN_vkVoidFunction)vkCreateImage;
    }
    if (!strcmp(name, "vkDestroyImage")) {
        if (!real_di) real_di = (PFN_vkDestroyImage)fn;
        return (PFN_vkVoidFunction)vkDestroyImage;
    }
    if (!strcmp(name, "vkAllocateMemory")) {
        if (!real_am) real_am = (PFN_vkAllocateMemory)fn;
        return (PFN_vkVoidFunction)vkAllocateMemory;
    }
    if (!strcmp(name, "vkFreeMemory")) {
        if (!real_fm) real_fm = (PFN_vkFreeMemory)fn;
        return (PFN_vkVoidFunction)vkFreeMemory;
    }
    if (!strcmp(name, "vkGetMemoryAndroidHardwareBufferANDROID")) {
        if (!real_gahb) real_gahb = (PFN_vkGetMemoryAndroidHardwareBufferANDROID)fn;
        return (PFN_vkVoidFunction)vkGetMemoryAndroidHardwareBufferANDROID;
    }
    if (!strcmp(name, "vkGetAndroidHardwareBufferPropertiesANDROID")) {
        if (!real_gahbp) real_gahbp = (PFN_vkGetAndroidHardwareBufferPropertiesANDROID)fn;
        return fn;
    }
    if (!strcmp(name, "vkCmdBlitImage")) {
        if (!real_blit) real_blit = (PFN_vkCmdBlitImage)fn;
        return (PFN_vkVoidFunction)shim_vkCmdBlitImage;
    }
    if (!strcmp(name, "vkCmdBlitImage2")) {
        if (!real_blit2) real_blit2 = (PFN_vkCmdBlitImage2)fn;
        return (PFN_vkVoidFunction)shim_vkCmdBlitImage2;
    }
    if (!strcmp(name, "vkCmdBlitImage2KHR")) {
        if (!real_blit2_khr) real_blit2_khr = (PFN_vkCmdBlitImage2)fn;
        return (PFN_vkVoidFunction)shim_vkCmdBlitImage2KHR;
    }
    return fn;
}

__attribute__((visibility("default")))
VKAPI_ATTR VkResult VKAPI_CALL vkCreateDevice(
        VkPhysicalDevice pd, const VkDeviceCreateInfo *ci,
        const VkAllocationCallbacks *alloc, VkDevice *dev) {
    if (!real_cd) ensure_vk();
    if (!real_cd) return VK_ERROR_INITIALIZATION_FAILED;
    VkResult r = real_cd(pd, ci, alloc, dev);
    if (r == VK_SUCCESS && dev && *dev && real_gdpa) {
        if (!real_ci) real_ci = (PFN_vkCreateImage)real_gdpa(*dev, "vkCreateImage");
        if (!real_di) real_di = (PFN_vkDestroyImage)real_gdpa(*dev, "vkDestroyImage");
        if (!real_am) real_am = (PFN_vkAllocateMemory)real_gdpa(*dev, "vkAllocateMemory");
        if (!real_fm) real_fm = (PFN_vkFreeMemory)real_gdpa(*dev, "vkFreeMemory");
        if (!real_gahb) real_gahb = (PFN_vkGetMemoryAndroidHardwareBufferANDROID)real_gdpa(*dev, "vkGetMemoryAndroidHardwareBufferANDROID");
        if (!real_gahbp) real_gahbp = (PFN_vkGetAndroidHardwareBufferPropertiesANDROID)real_gdpa(*dev, "vkGetAndroidHardwareBufferPropertiesANDROID");
        if (!real_qs) real_qs = (PFN_vkQueueSubmit)real_gdpa(*dev, "vkQueueSubmit");
        if (!real_qs2) real_qs2 = (PFN_vkQueueSubmit2)real_gdpa(*dev, "vkQueueSubmit2");
        if (!real_qs2_khr) real_qs2_khr = (PFN_vkQueueSubmit2)real_gdpa(*dev, "vkQueueSubmit2KHR");
        if (!real_blit) real_blit = (PFN_vkCmdBlitImage)real_gdpa(*dev, "vkCmdBlitImage");
        if (!real_blit2) real_blit2 = (PFN_vkCmdBlitImage2)real_gdpa(*dev, "vkCmdBlitImage2");
        if (!real_blit2_khr) real_blit2_khr = (PFN_vkCmdBlitImage2)real_gdpa(*dev, "vkCmdBlitImage2KHR");
    }
    return r;
}

__attribute__((visibility("default")))
PFN_vkVoidFunction VKAPI_CALL vkGetDeviceProcAddr(VkDevice dev, const char *name) {
    ensure_vk();
    PFN_vkVoidFunction fn = real_gdpa ? real_gdpa(dev, name) : NULL;
    if (!name) return fn;
    if (!strcmp(name, "vkGetPhysicalDeviceImageFormatProperties2")) {
        if (!real_gpifp2) real_gpifp2 = (PFN_vkGetPhysicalDeviceImageFormatProperties2)fn;
        return (PFN_vkVoidFunction)shim_vkGetPhysicalDeviceImageFormatProperties2;
    }
    if (!strcmp(name, "vkGetPhysicalDeviceImageFormatProperties2KHR")) {
        if (!real_gpifp2_khr) real_gpifp2_khr = (PFN_vkGetPhysicalDeviceImageFormatProperties2)fn;
        return (PFN_vkVoidFunction)shim_vkGetPhysicalDeviceImageFormatProperties2KHR;
    }
    if (!strcmp(name, "vkQueueSubmit2") && !fn && dev && real_gdpa) {
        if (!real_qs) real_qs = (PFN_vkQueueSubmit)real_gdpa(dev, "vkQueueSubmit");
        if (!real_qs2_khr) real_qs2_khr = (PFN_vkQueueSubmit2)real_gdpa(dev, "vkQueueSubmit2KHR");
        return real_qs2_khr ? (PFN_vkVoidFunction)real_qs2_khr : (PFN_vkVoidFunction)shim_vkQueueSubmit2;
    }
    return wrap_fn(name, fn, 1);
}

__attribute__((visibility("default")))
PFN_vkVoidFunction VKAPI_CALL vkGetInstanceProcAddr(VkInstance inst, const char *name) {
    ensure_vk();
    PFN_vkVoidFunction fn = real_gipa ? real_gipa(inst, name) : NULL;
    if (!name) return fn;
    if (!strcmp(name, "vkQueueSubmit2") || !strcmp(name, "vkQueueSubmit2KHR")) {
        if (!real_qs && inst && real_gipa) real_qs = (PFN_vkQueueSubmit)real_gipa(inst, "vkQueueSubmit");
        return (PFN_vkVoidFunction)shim_vkQueueSubmit2;
    }
    if (!fn) return fn;
    if (!strcmp(name, "vkGetDeviceProcAddr")) {
        if (!real_gdpa) real_gdpa = (PFN_vkGetDeviceProcAddr)fn;
        return (PFN_vkVoidFunction)vkGetDeviceProcAddr;
    }
    if (!strcmp(name, "vkCreateDevice")) {
        if (!real_cd) real_cd = (PFN_vkCreateDevice)fn;
        return (PFN_vkVoidFunction)vkCreateDevice;
    }
    if (!strcmp(name, "vkGetPhysicalDeviceImageFormatProperties2")) {
        if (!real_gpifp2) real_gpifp2 = (PFN_vkGetPhysicalDeviceImageFormatProperties2)fn;
        return (PFN_vkVoidFunction)shim_vkGetPhysicalDeviceImageFormatProperties2;
    }
    if (!strcmp(name, "vkGetPhysicalDeviceImageFormatProperties2KHR")) {
        if (!real_gpifp2_khr) real_gpifp2_khr = (PFN_vkGetPhysicalDeviceImageFormatProperties2)fn;
        return (PFN_vkVoidFunction)shim_vkGetPhysicalDeviceImageFormatProperties2KHR;
    }
    return wrap_fn(name, fn, 0);
}
