// Device-level Vulkan version probe.
//
// Why this exists: the pinned llama.cpp (v1.1.1) ggml-vulkan backend requires
// Vulkan 1.2. Its own check reads the *instance* version from
// vkEnumerateInstanceVersion(). On Android the loader/instance version is
// frequently higher (1.3) than the physical GPU driver's apiVersion (e.g. an
// Adreno 660 that reports 1.1.128). When that happens the backend registers,
// llama_supports_gpu_offload() answers true, the app offers GPU mode, and the
// driver then crashes (SIGSEGV) at model load the moment 1.2-only features are
// touched.
//
// The authoritative number is per *physical device*: VkPhysicalDeviceProperties
// .apiVersion. This probe creates a bare Vulkan 1.1 instance, enumerates the
// physical devices, and returns the highest apiVersion any of them reports.
//
// Three properties keep it safe and portable:
//   1. It calls only Vulkan 1.0 core entry points, so it cannot trip the same
//      1.2 code path that crashes the engine on a 1.1 driver.
//   2. It loads libvulkan.so with dlopen and resolves entry points at runtime,
//      so the shared library needs no link-time dependency on Vulkan. The exact
//      same object compiles and links in the CPU-only APK and the GPU APK.
//   3. On any phone with no Vulkan at all, dlopen fails and it returns 0.
//
// The symbol uses the standard JNI mangled name, so it is resolved by lookup on
// first call and needs no entry in llama-jni.cpp's RegisterNatives table.

#include <jni.h>
#include <dlfcn.h>
#include <cstdint>
#include <vector>

#include <vulkan/vulkan.h>

extern "C" JNIEXPORT jint JNICALL
Java_com_localmind_app_engine_LlamaEngine_nativeDeviceVulkanVersion(JNIEnv *, jobject) {
    void *lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (lib == nullptr) {
        return 0;
    }

    auto get_proc = reinterpret_cast<PFN_vkGetInstanceProcAddr>(
        dlsym(lib, "vkGetInstanceProcAddr"));
    auto create_instance = reinterpret_cast<PFN_vkCreateInstance>(
        dlsym(lib, "vkCreateInstance"));
    if (get_proc == nullptr || create_instance == nullptr) {
        dlclose(lib);
        return 0;
    }

    // Request only Vulkan 1.1 so instance creation never itself needs 1.2.
    VkApplicationInfo app_info{};
    app_info.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app_info.pApplicationName = "localmind-probe";
    app_info.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo create_info{};
    create_info.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    create_info.pApplicationInfo = &app_info;

    VkInstance instance = VK_NULL_HANDLE;
    if (create_instance(&create_info, nullptr, &instance) != VK_SUCCESS ||
        instance == VK_NULL_HANDLE) {
        dlclose(lib);
        return 0;
    }

    auto enumerate = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(
        get_proc(instance, "vkEnumeratePhysicalDevices"));
    auto get_props = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties>(
        get_proc(instance, "vkGetPhysicalDeviceProperties"));
    auto destroy = reinterpret_cast<PFN_vkDestroyInstance>(
        get_proc(instance, "vkDestroyInstance"));

    uint32_t best = 0;
    if (enumerate != nullptr && get_props != nullptr) {
        uint32_t count = 0;
        enumerate(instance, &count, nullptr);
        if (count > 0) {
            std::vector<VkPhysicalDevice> devices(count);
            if (enumerate(instance, &count, devices.data()) == VK_SUCCESS) {
                for (VkPhysicalDevice device : devices) {
                    VkPhysicalDeviceProperties props{};
                    get_props(device, &props);
                    if (props.apiVersion > best) {
                        best = props.apiVersion;
                    }
                }
            }
        }
    }

    if (destroy != nullptr) {
        destroy(instance, nullptr);
    }
    dlclose(lib);
    return static_cast<jint>(best);
}
