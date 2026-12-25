#pragma once

#include <vulkan/vulkan.h>

#include <cstddef>
#include <cstdint>
#include <stdexcept>
#include <vector>

namespace hoshi::upscale {

/** The device can't run the network, or a Vulkan call failed. */
class Error : public std::runtime_error {
    using std::runtime_error::runtime_error;
};

/**
 * Runs Real-ESRGAN animevideov3 as Vulkan compute shaders, 2x and brightness only. One thread at a
 * time. Weights are half floats in the order tools/upscale-model.py writes.
 */
class Engine {
public:
    Engine(const void* weights, std::size_t weightBytes, const std::vector<std::uint8_t>& pipelineCache);
    ~Engine();
    Engine(const Engine&) = delete;
    Engine& operator=(const Engine&) = delete;

    /** Takes a page with kPadding pixels of context on each side, as rows of 0xAARRGGBB. */
    void begin(int paddedWidth, int paddedHeight);
    std::uint32_t* pageRow(int y);
    void upload();

    /** Queues a tile of the page. x and y are even, and sizes are at most kMaxTile. */
    void run(int x, int y, int width, int height);
    void finish();

    /** A row of the brightness at twice the page's size, valid after finish(). */
    const std::uint8_t* outputRow(int y) const;
    int pageWidth() const { return width_; }
    int pageHeight() const { return height_; }

    std::vector<std::uint8_t> pipelineCache() const;

    static constexpr int kPadding = 18;
    static constexpr int kMaxTile = 250;

private:
    struct Buffer {
        VkBuffer handle = VK_NULL_HANDLE;
        VkDeviceMemory memory = VK_NULL_HANDLE;
        VkDeviceSize size = 0;
        void* data = nullptr;
    };
    struct Image {
        VkImage handle = VK_NULL_HANDLE;
        VkDeviceMemory memory = VK_NULL_HANDLE;
        VkImageView view = VK_NULL_HANDLE;
        int width = 0;
        int height = 0;
    };

    void createDevice();
    void createPipelines(const std::vector<std::uint8_t>& cache);
    void createCommands();
    void destroy();
    VkDeviceMemory allocate(const VkMemoryRequirements& requirements, VkMemoryPropertyFlags required, VkMemoryPropertyFlags preferred) const;
    Buffer createBuffer(VkDeviceSize size, VkBufferUsageFlags usage, VkMemoryPropertyFlags preferred) const;
    Image createImage(int width, int height, int layers, VkFormat format, VkImageUsageFlags usage) const;
    void destroyBuffer(Buffer& buffer) const;
    void destroyImage(Image& image) const;
    void updateDescriptors();
    void beginCommands(VkCommandBuffer commands) const;
    void submit(VkCommandBuffer commands, VkFence fence) const;

    // A tile is split into several submissions, so that the interface can draw in between.
    static constexpr int kInFlight = 2;
    static constexpr int kSubmissions = 6;

    VkInstance instance_ = VK_NULL_HANDLE;
    VkPhysicalDevice physicalDevice_ = VK_NULL_HANDLE;
    VkPhysicalDeviceMemoryProperties memoryProperties_{};
    VkDevice device_ = VK_NULL_HANDLE;
    std::uint32_t queueFamily_ = 0;
    VkQueue queue_ = VK_NULL_HANDLE;
    VkSampler sampler_ = VK_NULL_HANDLE;
    VkDescriptorPool descriptorPool_ = VK_NULL_HANDLE;
    VkDescriptorSetLayout setLayouts_[2]{};
    VkPipelineLayout pipelineLayouts_[2]{};
    VkPipelineCache pipelineCache_ = VK_NULL_HANDLE;
    VkPipeline pipelines_[3]{};
    VkDescriptorSet sets_[4]{};
    VkCommandPool commandPool_ = VK_NULL_HANDLE;
    VkCommandBuffer uploadCommands_ = VK_NULL_HANDLE;
    VkCommandBuffer tileCommands_[kInFlight * kSubmissions]{};
    VkFence fences_[kInFlight]{};
    Buffer weights_;
    Buffer staging_;
    Buffer output_;
    Image page_;
    Image features_[2];
    int width_ = 0;
    int height_ = 0;
    int outputStride_ = 0;
    int queuedTiles_ = 0;
};

}  // namespace hoshi::upscale
