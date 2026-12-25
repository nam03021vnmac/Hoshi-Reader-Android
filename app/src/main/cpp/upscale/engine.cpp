#include "engine.h"

#include <algorithm>
#include <cstring>
#include <string>

namespace hoshi::upscale {

namespace {

const std::uint32_t kConvolutionShader[] = {
#include "convolution.spv.inc"
};
const std::uint32_t kOutputShader[] = {
#include "output.spv.inc"
};

// The network: a convolution from RGB, 16 between 64 channels, and one to the four output pixels.
constexpr int kLayers = 18;
constexpr int kChannelGroups = 16;  // four channels each
constexpr int kVectorsPerKernel = 9 * 4;

// These match the shaders.
constexpr int kGroupSize = 8;
constexpr int kBlockWidth = 2;
constexpr int kBlockHeight = 2;
constexpr int kBlockGroups = 2;

constexpr int kFeatureSize = Engine::kMaxTile + 2 * Engine::kPadding;
// Blocks reach a few pixels past an odd tile. Those results are unused but must be readable.
constexpr int kSpareMargin = 4;
constexpr std::uint64_t kTimeoutNanoseconds = 10'000'000'000;

struct PushConstants {
    std::int32_t offsetX, offsetY;
    std::int32_t width, height;
    std::int32_t weights;  // index of the first kernel vector
    std::int32_t biases;
    std::int32_t stride;
};

enum PipelineIndex { kInputPipeline, kBodyPipeline, kOutputPipeline };

void check(VkResult result, const char* step) {
    if (result != VK_SUCCESS) throw Error(std::string(step) + " failed with Vulkan error " + std::to_string(result));
}

int groups(int size, int perGroup) { return (size + perGroup - 1) / perGroup; }

std::size_t weightVectors() {
    std::size_t total = 0;
    for (int layer = 0; layer < kLayers; layer++) {
        const std::size_t inputs = layer == 0 ? 1 : kChannelGroups;
        const std::size_t outputs = layer == kLayers - 1 ? 1 : kChannelGroups;
        total += outputs * (inputs * kVectorsPerKernel + 2);
    }
    return total;
}

}  // namespace

Engine::Engine(const void* weights, std::size_t weightBytes, const std::vector<std::uint8_t>& pipelineCache) {
    if (weightBytes != weightVectors() * 4 * sizeof(std::uint16_t)) throw Error("Unexpected size of the model weights");
    try {
        createDevice();
        weights_ = createBuffer(weightBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        std::memcpy(weights_.data, weights, weightBytes);
        for (auto& image : features_) {
            image = createImage(kFeatureSize, kFeatureSize, kChannelGroups, VK_FORMAT_R16G16B16A16_SFLOAT,
                VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT);
        }
        createPipelines(pipelineCache);
        createCommands();
    } catch (...) {
        destroy();
        throw;
    }
}

Engine::~Engine() { destroy(); }

void Engine::createDevice() {
    VkApplicationInfo application{};
    application.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    application.apiVersion = VK_API_VERSION_1_1;
    VkInstanceCreateInfo instanceInfo{};
    instanceInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instanceInfo.pApplicationInfo = &application;
    check(vkCreateInstance(&instanceInfo, nullptr, &instance_), "Starting Vulkan 1.1");

    std::uint32_t count = 1;
    const VkResult found = vkEnumeratePhysicalDevices(instance_, &count, &physicalDevice_);
    if ((found != VK_SUCCESS && found != VK_INCOMPLETE) || count == 0) throw Error("There is no Vulkan device");
    VkPhysicalDeviceProperties properties;
    vkGetPhysicalDeviceProperties(physicalDevice_, &properties);
    if (properties.apiVersion < VK_API_VERSION_1_1) throw Error("The GPU driver doesn't support Vulkan 1.1");
    if (properties.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU) throw Error("There is no GPU, only a software driver");
    vkGetPhysicalDeviceMemoryProperties(physicalDevice_, &memoryProperties_);

    vkEnumerateDeviceExtensionProperties(physicalDevice_, nullptr, &count, nullptr);
    std::vector<VkExtensionProperties> extensions(count);
    vkEnumerateDeviceExtensionProperties(physicalDevice_, nullptr, &count, extensions.data());
    const auto supports = [&](const char* name) {
        return std::any_of(extensions.begin(), extensions.end(), [&](const auto& extension) {
            return std::strcmp(extension.extensionName, name) == 0;
        });
    };
    if (!supports(VK_KHR_SHADER_FLOAT16_INT8_EXTENSION_NAME)) throw Error("The GPU doesn't support 16-bit arithmetic");

    // Not exported by the Vulkan library of Android 8, which only has version 1.0.
    const auto getFeatures = reinterpret_cast<PFN_vkGetPhysicalDeviceFeatures2>(
        vkGetInstanceProcAddr(instance_, "vkGetPhysicalDeviceFeatures2"));
    if (!getFeatures) throw Error("The Vulkan driver is incomplete");
    VkPhysicalDeviceShaderFloat16Int8Features float16{};
    float16.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES;
    VkPhysicalDevice16BitStorageFeatures storage16{};
    storage16.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_16BIT_STORAGE_FEATURES;
    storage16.pNext = &float16;
    VkPhysicalDeviceFeatures2 features{};
    features.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
    features.pNext = &storage16;
    getFeatures(physicalDevice_, &features);
    if (!float16.shaderFloat16 || !storage16.storageBuffer16BitAccess) throw Error("The GPU doesn't support 16-bit arithmetic");
    float16 = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES, nullptr, VK_TRUE, VK_FALSE};
    storage16 = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_16BIT_STORAGE_FEATURES, &float16, VK_TRUE, VK_FALSE, VK_FALSE, VK_FALSE};

    vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice_, &count, nullptr);
    std::vector<VkQueueFamilyProperties> families(count);
    vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice_, &count, families.data());
    const auto family = std::find_if(families.begin(), families.end(), [](const auto& candidate) {
        return (candidate.queueFlags & VK_QUEUE_COMPUTE_BIT) != 0;
    });
    if (family == families.end()) throw Error("The GPU has no compute queue");
    queueFamily_ = static_cast<std::uint32_t>(family - families.begin());

    std::vector<const char*> enabled{VK_KHR_SHADER_FLOAT16_INT8_EXTENSION_NAME};
    const float priority = 0;
    VkDeviceQueueGlobalPriorityCreateInfoEXT lowPriority{};
    lowPriority.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_GLOBAL_PRIORITY_CREATE_INFO_EXT;
    lowPriority.globalPriority = VK_QUEUE_GLOBAL_PRIORITY_LOW_EXT;
    VkDeviceQueueCreateInfo queueInfo{};
    queueInfo.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    queueInfo.queueFamilyIndex = queueFamily_;
    queueInfo.queueCount = 1;
    queueInfo.pQueuePriorities = &priority;
    // Lets the interface's own drawing go first. The two extensions are the same.
    for (const char* name : {"VK_KHR_global_priority", VK_EXT_GLOBAL_PRIORITY_EXTENSION_NAME}) {
        if (!supports(name)) continue;
        enabled.push_back(name);
        queueInfo.pNext = &lowPriority;
        break;
    }
    VkDeviceCreateInfo deviceInfo{};
    deviceInfo.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    deviceInfo.pNext = &storage16;
    deviceInfo.queueCreateInfoCount = 1;
    deviceInfo.pQueueCreateInfos = &queueInfo;
    deviceInfo.enabledExtensionCount = static_cast<std::uint32_t>(enabled.size());
    deviceInfo.ppEnabledExtensionNames = enabled.data();
    VkResult result = vkCreateDevice(physicalDevice_, &deviceInfo, nullptr, &device_);
    if (result != VK_SUCCESS && queueInfo.pNext) {
        queueInfo.pNext = nullptr;
        deviceInfo.enabledExtensionCount = 1;
        result = vkCreateDevice(physicalDevice_, &deviceInfo, nullptr, &device_);
    }
    check(result, "Opening the GPU");
    vkGetDeviceQueue(device_, queueFamily_, 0, &queue_);
}

void Engine::createPipelines(const std::vector<std::uint8_t>& cache) {
    VkSamplerCreateInfo samplerInfo{};
    samplerInfo.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
    check(vkCreateSampler(device_, &samplerInfo, nullptr, &sampler_), "Creating a sampler");

    const VkDescriptorPoolSize sizes[] = {
        {VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 5},
        {VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 3},
        {VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 5},
    };
    VkDescriptorPoolCreateInfo poolInfo{};
    poolInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    poolInfo.maxSets = 4;
    poolInfo.poolSizeCount = 3;
    poolInfo.pPoolSizes = sizes;
    check(vkCreateDescriptorPool(device_, &poolInfo, nullptr, &descriptorPool_), "Creating descriptors");

    const VkPushConstantRange pushRange{VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(PushConstants)};
    for (int index = 0; index < 2; index++) {
        const bool output = index == 1;
        VkDescriptorSetLayoutBinding bindings[4]{};
        for (std::uint32_t binding = 0; binding < 4; binding++) {
            bindings[binding] = {binding, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};
        }
        bindings[0].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        bindings[1].descriptorType = output ? VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER : VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
        VkDescriptorSetLayoutCreateInfo setInfo{};
        setInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
        setInfo.bindingCount = output ? 4 : 3;
        setInfo.pBindings = bindings;
        check(vkCreateDescriptorSetLayout(device_, &setInfo, nullptr, &setLayouts_[index]), "Creating descriptors");
        VkPipelineLayoutCreateInfo layoutInfo{};
        layoutInfo.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
        layoutInfo.setLayoutCount = 1;
        layoutInfo.pSetLayouts = &setLayouts_[index];
        layoutInfo.pushConstantRangeCount = 1;
        layoutInfo.pPushConstantRanges = &pushRange;
        check(vkCreatePipelineLayout(device_, &layoutInfo, nullptr, &pipelineLayouts_[index]), "Creating a pipeline layout");
    }
    const VkDescriptorSetLayout setLayouts[] = {setLayouts_[0], setLayouts_[0], setLayouts_[0], setLayouts_[1]};
    VkDescriptorSetAllocateInfo setInfo{};
    setInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
    setInfo.descriptorPool = descriptorPool_;
    setInfo.descriptorSetCount = 4;
    setInfo.pSetLayouts = setLayouts;
    check(vkAllocateDescriptorSets(device_, &setInfo, sets_), "Creating descriptors");

    // Drivers ignore data from another version of themselves.
    VkPipelineCacheCreateInfo cacheInfo{};
    cacheInfo.sType = VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO;
    cacheInfo.initialDataSize = cache.size();
    cacheInfo.pInitialData = cache.data();
    check(vkCreatePipelineCache(device_, &cacheInfo, nullptr, &pipelineCache_), "Creating a pipeline cache");

    const auto createPipeline = [&](const std::uint32_t* code, std::size_t bytes, std::int32_t inputGroups, VkPipelineLayout layout) {
        VkShaderModuleCreateInfo moduleInfo{};
        moduleInfo.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        moduleInfo.codeSize = bytes;
        moduleInfo.pCode = code;
        VkShaderModule module;
        check(vkCreateShaderModule(device_, &moduleInfo, nullptr, &module), "Loading a shader");
        const VkSpecializationMapEntry entry{0, 0, sizeof(inputGroups)};
        const VkSpecializationInfo specialization{1, &entry, sizeof(inputGroups), &inputGroups};
        VkComputePipelineCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
        info.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        info.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
        info.stage.module = module;
        info.stage.pName = "main";
        info.stage.pSpecializationInfo = &specialization;
        info.layout = layout;
        VkPipeline pipeline = VK_NULL_HANDLE;
        const VkResult result = vkCreateComputePipelines(device_, pipelineCache_, 1, &info, nullptr, &pipeline);
        vkDestroyShaderModule(device_, module, nullptr);
        check(result, "Compiling a shader");
        return pipeline;
    };
    pipelines_[kInputPipeline] = createPipeline(kConvolutionShader, sizeof(kConvolutionShader), 1, pipelineLayouts_[0]);
    pipelines_[kBodyPipeline] = createPipeline(kConvolutionShader, sizeof(kConvolutionShader), kChannelGroups, pipelineLayouts_[0]);
    pipelines_[kOutputPipeline] = createPipeline(kOutputShader, sizeof(kOutputShader), kChannelGroups, pipelineLayouts_[1]);
}

void Engine::createCommands() {
    VkCommandPoolCreateInfo poolInfo{};
    poolInfo.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
    poolInfo.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    poolInfo.queueFamilyIndex = queueFamily_;
    check(vkCreateCommandPool(device_, &poolInfo, nullptr, &commandPool_), "Creating commands");
    VkCommandBufferAllocateInfo allocateInfo{};
    allocateInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    allocateInfo.commandPool = commandPool_;
    allocateInfo.commandBufferCount = 1;
    check(vkAllocateCommandBuffers(device_, &allocateInfo, &uploadCommands_), "Creating commands");
    allocateInfo.commandBufferCount = kInFlight * kSubmissions;
    check(vkAllocateCommandBuffers(device_, &allocateInfo, tileCommands_), "Creating commands");
    VkFenceCreateInfo fenceInfo{};
    fenceInfo.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    fenceInfo.flags = VK_FENCE_CREATE_SIGNALED_BIT;
    for (auto& fence : fences_) check(vkCreateFence(device_, &fenceInfo, nullptr, &fence), "Creating a fence");
}

VkDeviceMemory Engine::allocate(
    const VkMemoryRequirements& requirements, VkMemoryPropertyFlags required, VkMemoryPropertyFlags preferred) const {
    for (const VkMemoryPropertyFlags wanted : {required | preferred, required}) {
        for (std::uint32_t type = 0; type < memoryProperties_.memoryTypeCount; type++) {
            if (!(requirements.memoryTypeBits >> type & 1)) continue;
            if ((memoryProperties_.memoryTypes[type].propertyFlags & wanted) != wanted) continue;
            VkMemoryAllocateInfo info{};
            info.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
            info.allocationSize = requirements.size;
            info.memoryTypeIndex = type;
            VkDeviceMemory memory = VK_NULL_HANDLE;
            check(vkAllocateMemory(device_, &info, nullptr, &memory), "Allocating GPU memory");
            return memory;
        }
    }
    throw Error("The GPU has no suitable memory");
}

Engine::Buffer Engine::createBuffer(VkDeviceSize size, VkBufferUsageFlags usage, VkMemoryPropertyFlags preferred) const {
    Buffer buffer;
    buffer.size = size;
    try {
        VkBufferCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
        info.size = size;
        info.usage = usage;
        check(vkCreateBuffer(device_, &info, nullptr, &buffer.handle), "Creating a buffer");
        VkMemoryRequirements requirements;
        vkGetBufferMemoryRequirements(device_, buffer.handle, &requirements);
        buffer.memory = allocate(
            requirements, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, preferred);
        check(vkBindBufferMemory(device_, buffer.handle, buffer.memory, 0), "Binding a buffer");
        check(vkMapMemory(device_, buffer.memory, 0, VK_WHOLE_SIZE, 0, &buffer.data), "Mapping a buffer");
        return buffer;
    } catch (...) {
        destroyBuffer(buffer);
        throw;
    }
}

Engine::Image Engine::createImage(int width, int height, int layers, VkFormat format, VkImageUsageFlags usage) const {
    Image image;
    image.width = width;
    image.height = height;
    try {
        VkImageCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
        info.imageType = VK_IMAGE_TYPE_2D;
        info.format = format;
        info.extent = {static_cast<std::uint32_t>(width), static_cast<std::uint32_t>(height), 1};
        info.mipLevels = 1;
        info.arrayLayers = static_cast<std::uint32_t>(layers);
        info.samples = VK_SAMPLE_COUNT_1_BIT;
        info.usage = usage;
        check(vkCreateImage(device_, &info, nullptr, &image.handle), "Creating an image");
        VkMemoryRequirements requirements;
        vkGetImageMemoryRequirements(device_, image.handle, &requirements);
        image.memory = allocate(requirements, 0, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        check(vkBindImageMemory(device_, image.handle, image.memory, 0), "Binding an image");
        VkImageViewCreateInfo viewInfo{};
        viewInfo.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
        viewInfo.image = image.handle;
        viewInfo.viewType = VK_IMAGE_VIEW_TYPE_2D_ARRAY;
        viewInfo.format = format;
        viewInfo.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, static_cast<std::uint32_t>(layers)};
        check(vkCreateImageView(device_, &viewInfo, nullptr, &image.view), "Creating an image");
        return image;
    } catch (...) {
        destroyImage(image);
        throw;
    }
}

void Engine::updateDescriptors() {
    const VkImageView sources[] = {page_.view, features_[0].view, features_[1].view, features_[0].view};
    const VkImageView targets[] = {features_[0].view, features_[1].view, features_[0].view, page_.view};
    for (int set = 0; set < 4; set++) {
        const bool output = set == 3;
        const VkDescriptorImageInfo images[] = {
            {sampler_, sources[set], VK_IMAGE_LAYOUT_GENERAL}, {sampler_, targets[set], VK_IMAGE_LAYOUT_GENERAL},
        };
        const VkDescriptorBufferInfo buffers[] = {{weights_.handle, 0, VK_WHOLE_SIZE}, {output_.handle, 0, VK_WHOLE_SIZE}};
        VkWriteDescriptorSet writes[4]{};
        for (std::uint32_t binding = 0; binding < 4; binding++) {
            writes[binding].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
            writes[binding].dstSet = sets_[set];
            writes[binding].dstBinding = binding;
            writes[binding].descriptorCount = 1;
            writes[binding].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
            if (binding < 2) writes[binding].pImageInfo = &images[binding];
            else writes[binding].pBufferInfo = &buffers[binding - 2];
        }
        writes[0].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        writes[1].descriptorType = output ? VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER : VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
        vkUpdateDescriptorSets(device_, output ? 4 : 3, writes, 0, nullptr);
    }
}

void Engine::begin(int paddedWidth, int paddedHeight) {
    finish();
    const int width = paddedWidth - 2 * kPadding;
    const int height = paddedHeight - 2 * kPadding;
    if (width <= 0 || height <= 0) throw Error("The page is empty");
    const int stride = (width + 1) / 2;
    const VkDeviceSize pageBytes = static_cast<VkDeviceSize>(paddedWidth) * paddedHeight * 4;
    // Odd sizes round up to whole blocks of two pixels.
    const VkDeviceSize outputBytes = static_cast<VkDeviceSize>(stride) * 4 * height * 2;
    if (staging_.size < pageBytes) {
        destroyBuffer(staging_);
        staging_ = createBuffer(pageBytes, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, 0);
    }
    bool changed = false;
    if (output_.size < outputBytes) {
        destroyBuffer(output_);
        output_ = createBuffer(outputBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, VK_MEMORY_PROPERTY_HOST_CACHED_BIT);
        changed = true;
    }
    if (page_.width < paddedWidth + kSpareMargin || page_.height < paddedHeight + kSpareMargin) {
        const int newWidth = std::max(page_.width, paddedWidth + kSpareMargin);
        const int newHeight = std::max(page_.height, paddedHeight + kSpareMargin);
        destroyImage(page_);
        page_ = createImage(newWidth, newHeight, 1, VK_FORMAT_B8G8R8A8_UNORM,
            VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
        changed = true;
    }
    if (changed) updateDescriptors();
    width_ = width;
    height_ = height;
    outputStride_ = stride;
    queuedTiles_ = 0;
}

std::uint32_t* Engine::pageRow(int y) {
    return static_cast<std::uint32_t*>(staging_.data) + static_cast<std::size_t>(y) * (width_ + 2 * kPadding);
}

void Engine::upload() {
    beginCommands(uploadCommands_);
    VkImageMemoryBarrier layouts[3]{};
    const VkImage images[] = {page_.handle, features_[0].handle, features_[1].handle};
    for (int index = 0; index < 3; index++) {
        layouts[index].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        layouts[index].dstAccessMask = index == 0 ? VK_ACCESS_TRANSFER_WRITE_BIT : VK_ACCESS_SHADER_WRITE_BIT;
        layouts[index].oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        layouts[index].newLayout = VK_IMAGE_LAYOUT_GENERAL;
        layouts[index].srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        layouts[index].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        layouts[index].image = images[index];
        layouts[index].subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, VK_REMAINING_ARRAY_LAYERS};
    }
    vkCmdPipelineBarrier(uploadCommands_, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
        VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 0, nullptr, 0, nullptr, 3, layouts);
    VkBufferImageCopy copy{};
    copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    copy.imageExtent = {
        static_cast<std::uint32_t>(width_ + 2 * kPadding), static_cast<std::uint32_t>(height_ + 2 * kPadding), 1,
    };
    vkCmdCopyBufferToImage(uploadCommands_, staging_.handle, page_.handle, VK_IMAGE_LAYOUT_GENERAL, 1, &copy);
    VkMemoryBarrier barrier{};
    barrier.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
    barrier.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    barrier.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    vkCmdPipelineBarrier(uploadCommands_, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        0, 1, &barrier, 0, nullptr, 0, nullptr);
    submit(uploadCommands_, VK_NULL_HANDLE);
}

void Engine::run(int x, int y, int width, int height) {
    if (x < 0 || y < 0 || x % 2 != 0 || width <= 0 || height <= 0 || width > kMaxTile || height > kMaxTile ||
        x + width > width_ || y + height > height_) {
        throw Error("The tile is outside the page");
    }
    const int slot = queuedTiles_ % kInFlight;
    check(vkWaitForFences(device_, 1, &fences_[slot], VK_TRUE, kTimeoutNanoseconds), "Waiting for the GPU");
    std::int32_t weights = 0;
    int layer = 0;
    for (int submission = 0; submission < kSubmissions; submission++) {
        VkCommandBuffer commands = tileCommands_[slot * kSubmissions + submission];
        beginCommands(commands);
        for (; layer < (submission + 1) * kLayers / kSubmissions; layer++) {
            const bool input = layer == 0;
            const bool output = layer == kLayers - 1;
            const int inputGroups = input ? 1 : kChannelGroups;
            const int outputGroups = output ? 1 : kChannelGroups;
            // Each layer loses a pixel on every side, so nothing outside the tile's context is needed.
            const int context = kLayers - 1 - layer;
            const PushConstants constants{
                input || output ? x : 0, input || output ? y : 0, width + 2 * context, height + 2 * context,
                weights, weights + outputGroups * inputGroups * kVectorsPerKernel, outputStride_,
            };
            weights = constants.biases + 2 * outputGroups;
            const VkPipelineLayout layout = pipelineLayouts_[output];
            vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_COMPUTE,
                pipelines_[output ? kOutputPipeline : input ? kInputPipeline : kBodyPipeline]);
            const int set = output ? 3 : input ? 0 : layer % 2 == 1 ? 1 : 2;
            vkCmdBindDescriptorSets(commands, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, 1, &sets_[set], 0, nullptr);
            vkCmdPushConstants(commands, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(constants), &constants);
            const int blockWidth = output ? 2 : kBlockWidth;
            const int blockHeight = output ? 1 : kBlockHeight;
            vkCmdDispatch(commands, groups(constants.width, blockWidth * kGroupSize),
                groups(constants.height, blockHeight * kGroupSize), output ? 1 : kChannelGroups / kBlockGroups);
            VkMemoryBarrier barrier{};
            barrier.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
            barrier.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
            barrier.dstAccessMask = output ? VK_ACCESS_HOST_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT
                                           : VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;
            vkCmdPipelineBarrier(commands, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | (output ? VK_PIPELINE_STAGE_HOST_BIT : 0),
                0, 1, &barrier, 0, nullptr, 0, nullptr);
        }
        const bool last = submission == kSubmissions - 1;
        if (last) check(vkResetFences(device_, 1, &fences_[slot]), "Preparing a tile");
        submit(commands, last ? fences_[slot] : VK_NULL_HANDLE);
    }
    queuedTiles_++;
}

void Engine::finish() {
    check(vkWaitForFences(device_, kInFlight, fences_, VK_TRUE, kTimeoutNanoseconds), "Waiting for the GPU");
}

const std::uint8_t* Engine::outputRow(int y) const {
    return static_cast<const std::uint8_t*>(output_.data) + static_cast<std::size_t>(y) * outputStride_ * 4;
}

std::vector<std::uint8_t> Engine::pipelineCache() const {
    std::size_t size = 0;
    if (vkGetPipelineCacheData(device_, pipelineCache_, &size, nullptr) != VK_SUCCESS) return {};
    std::vector<std::uint8_t> data(size);
    if (vkGetPipelineCacheData(device_, pipelineCache_, &size, data.data()) != VK_SUCCESS) return {};
    data.resize(size);
    return data;
}

void Engine::beginCommands(VkCommandBuffer commands) const {
    VkCommandBufferBeginInfo info{};
    info.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    info.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    check(vkBeginCommandBuffer(commands, &info), "Recording commands");
}

void Engine::submit(VkCommandBuffer commands, VkFence fence) const {
    check(vkEndCommandBuffer(commands), "Recording commands");
    VkSubmitInfo info{};
    info.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    info.commandBufferCount = 1;
    info.pCommandBuffers = &commands;
    check(vkQueueSubmit(queue_, 1, &info, fence), "Starting GPU work");
}

void Engine::destroyBuffer(Buffer& buffer) const {
    vkDestroyBuffer(device_, buffer.handle, nullptr);
    vkFreeMemory(device_, buffer.memory, nullptr);
    buffer = {};
}

void Engine::destroyImage(Image& image) const {
    vkDestroyImageView(device_, image.view, nullptr);
    vkDestroyImage(device_, image.handle, nullptr);
    vkFreeMemory(device_, image.memory, nullptr);
    image = {};
}

void Engine::destroy() {
    if (device_) {
        vkDeviceWaitIdle(device_);
        for (auto fence : fences_) vkDestroyFence(device_, fence, nullptr);
        vkDestroyCommandPool(device_, commandPool_, nullptr);
        for (auto pipeline : pipelines_) vkDestroyPipeline(device_, pipeline, nullptr);
        vkDestroyPipelineCache(device_, pipelineCache_, nullptr);
        for (auto layout : pipelineLayouts_) vkDestroyPipelineLayout(device_, layout, nullptr);
        vkDestroyDescriptorPool(device_, descriptorPool_, nullptr);
        for (auto layout : setLayouts_) vkDestroyDescriptorSetLayout(device_, layout, nullptr);
        vkDestroySampler(device_, sampler_, nullptr);
        destroyImage(page_);
        for (auto& image : features_) destroyImage(image);
        for (auto* buffer : {&weights_, &staging_, &output_}) destroyBuffer(*buffer);
        vkDestroyDevice(device_, nullptr);
    }
    if (instance_) vkDestroyInstance(instance_, nullptr);
}

}  // namespace hoshi::upscale
