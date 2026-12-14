# Idempotent CMake patcher for llama.cpp's ggml-vulkan.cpp (pinned v1.1.1).
# Applies three Android/Mali responsiveness & thermal fixes:
#   1. GGML_VK_NO_SPIN_WAIT: blocking vkWaitForFences instead of 100% CPU busy-spin in ggml_vk_wait_for_fence().
#   2. GGML_VK_LOW_PRIORITY: VK_KHR_global_priority + VK_QUEUE_GLOBAL_PRIORITY_LOW_KHR on compute/transfer queues
#      (verified via ext_props + VkQueueFamilyGlobalPriorityPropertiesKHR, with safe fallback if vkCreateDevice rejects it).
#   3. ARM Mali (vendor_id == 0x13b5) mobile flops_cap (~2 GFLOP/submit, overridable via GGML_VK_MAX_GFLOPS_PER_SUBMIT)
#      so Vulkan submits never starve Android SurfaceFlinger/HWUI on shared mobile GPU queues.

function(_koma_vk_replace_unique content_var anchor replacement label target_file)
    set(_src "${${content_var}}")
    string(FIND "${_src}" "${anchor}" _first_pos)
    if(_first_pos EQUAL -1)
        message(FATAL_ERROR "koma_patch_ggml_vulkan: missing expected anchor for '${label}' in ${target_file}")
    endif()
    string(FIND "${_src}" "${anchor}" _last_pos REVERSE)
    if(NOT _first_pos EQUAL _last_pos)
        message(FATAL_ERROR "koma_patch_ggml_vulkan: ambiguous anchor (multiple matches) for '${label}' in ${target_file}")
    endif()
    string(REPLACE "${anchor}" "${replacement}" _dst "${_src}")
    if(_dst STREQUAL "${_src}")
        message(FATAL_ERROR "koma_patch_ggml_vulkan: replacement produced no change for '${label}' in ${target_file}")
    endif()
    set(${content_var} "${_dst}" PARENT_SCOPE)
endfunction()

function(koma_patch_ggml_vulkan target_file)
    if(NOT EXISTS "${target_file}")
        message(FATAL_ERROR "koma_patch_ggml_vulkan: file not found: ${target_file}")
    endif()

    file(READ "${target_file}" _content)

    set(_marker "/* KOMA_VULKAN_PATCH_V1 */")
    string(FIND "${_content}" "${_marker}" _has_marker)
    string(FIND "${_content}" "GGML_VK_NO_SPIN_WAIT" _has_no_spin)
    string(FIND "${_content}" "GGML_VK_LOW_PRIORITY" _has_low_prio)
    string(FIND "${_content}" "GGML_VK_MAX_GFLOPS_PER_SUBMIT" _has_flops_cap)

    if(NOT _has_marker EQUAL -1 AND NOT _has_no_spin EQUAL -1 AND NOT _has_low_prio EQUAL -1 AND NOT _has_flops_cap EQUAL -1)
        message(STATUS "koma_patch_ggml_vulkan: already patched (${target_file})")
        return()
    endif()
    if(NOT _has_marker EQUAL -1 OR NOT _has_no_spin EQUAL -1 OR NOT _has_low_prio EQUAL -1 OR NOT _has_flops_cap EQUAL -1)
        message(FATAL_ERROR "koma_patch_ggml_vulkan: partial patch state detected in ${target_file}; clean _deps/llama_src-src and reconfigure")
    endif()

    # 1. GGML_VK_NO_SPIN_WAIT in ggml_vk_wait_for_fence()
    set(_anchor_fence [=[void ggml_vk_wait_for_fence(ggml_backend_vk_context * ctx) {
    // Use waitForFences while most of the graph executes. Hopefully the CPU can sleep
    // during this wait.
    if (ctx->almost_ready_fence_pending) {
        VK_CHECK(ctx->device->device.waitForFences({ ctx->almost_ready_fence }, true, UINT64_MAX), "almost_ready_fence", ctx->device);
        ctx->device->device.resetFences({ ctx->almost_ready_fence });
        ctx->almost_ready_fence_pending = false;
    }

    // Spin (w/pause) waiting for the graph to finish executing.]=])

    set(_replace_fence [=[/* KOMA_VULKAN_PATCH_V1 */
void ggml_vk_wait_for_fence(ggml_backend_vk_context * ctx) {
    // Use waitForFences while most of the graph executes. Hopefully the CPU can sleep
    // during this wait.
    if (ctx->almost_ready_fence_pending) {
        VK_CHECK(ctx->device->device.waitForFences({ ctx->almost_ready_fence }, true, UINT64_MAX), "almost_ready_fence", ctx->device);
        ctx->device->device.resetFences({ ctx->almost_ready_fence });
        ctx->almost_ready_fence_pending = false;
    }

    static const bool no_spin_wait = []() {
        const char * env = getenv("GGML_VK_NO_SPIN_WAIT");
        const bool enabled = env != nullptr && env[0] != '\0' && strcmp(env, "0") != 0;
        if (enabled) {
            GGML_LOG_INFO("ggml_vulkan: GGML_VK_NO_SPIN_WAIT enabled (blocking vkWaitForFences)\n");
        }
        return enabled;
    }();
    if (no_spin_wait) {
        VK_CHECK(ctx->device->device.waitForFences({ ctx->fence }, true, UINT64_MAX), "fence", ctx->device);
        ctx->device->device.resetFences({ ctx->fence });
        return;
    }

    // Spin (w/pause) waiting for the graph to finish executing.]=])

    _koma_vk_replace_unique(_content "${_anchor_fence}" "${_replace_fence}" "ggml_vk_wait_for_fence" "${target_file}")

    # 2a. Detect VK_KHR_global_priority in device extension properties
    set(_anchor_ext_decl [=[        bool workgroup_memory_explicit_layout_support = false;
        bool shader_clock_support = false;]=])

    set(_replace_ext_decl [=[        bool workgroup_memory_explicit_layout_support = false;
        bool shader_clock_support = false;
        bool global_priority_support = false;]=])

    _koma_vk_replace_unique(_content "${_anchor_ext_decl}" "${_replace_ext_decl}" "global_priority_support_decl" "${target_file}")

    set(_anchor_ext_loop [=[            } else if (strcmp("VK_EXT_device_fault", properties.extensionName) == 0) {
                device->device_fault = true;
            }
        }]=])

    set(_replace_ext_loop [=[            } else if (strcmp("VK_EXT_device_fault", properties.extensionName) == 0) {
                device->device_fault = true;
#if defined(VK_KHR_global_priority)
            } else if (strcmp(VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME, properties.extensionName) == 0) {
                global_priority_support = true;
#endif
            }
        }]=])

    _koma_vk_replace_unique(_content "${_anchor_ext_loop}" "${_replace_ext_loop}" "global_priority_ext_probe" "${target_file}")

    # 2b. GGML_VK_LOW_PRIORITY queue priority chaining & safe createDevice fallback
    set(_anchor_create_dev [=[        device->name = GGML_VK_NAME + std::to_string(idx);

        device_create_info
            .setFlags(vk::DeviceCreateFlags())
            .setQueueCreateInfos(device_queue_create_infos)
            .setPEnabledExtensionNames(device_extensions);
        device_create_info.setPNext(&device_features2);
        device->device = device->physical_device.createDevice(device_create_info);]=])

    set(_replace_create_dev [=[        device->name = GGML_VK_NAME + std::to_string(idx);

        bool low_global_priority_chained = false;
        size_t low_prio_ext_idx = std::numeric_limits<size_t>::max();
#if defined(VK_KHR_global_priority)
        VkDeviceQueueGlobalPriorityCreateInfoKHR low_global_prio_info{};
        low_global_prio_info.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_GLOBAL_PRIORITY_CREATE_INFO_KHR;
        low_global_prio_info.pNext = nullptr;
        low_global_prio_info.globalPriority = VK_QUEUE_GLOBAL_PRIORITY_LOW_KHR;
        {
            const char * env_low_prio = getenv("GGML_VK_LOW_PRIORITY");
            const bool want_low_prio = global_priority_support &&
                env_low_prio != nullptr && env_low_prio[0] != '\0' && strcmp(env_low_prio, "0") != 0;
            if (want_low_prio) {
                std::vector<bool> qf_supports_low(queue_family_props.size(), true);
                auto pfn_get_qf_props2 = reinterpret_cast<PFN_vkGetPhysicalDeviceQueueFamilyProperties2>(
                    vkGetInstanceProcAddr(vk_instance.instance, "vkGetPhysicalDeviceQueueFamilyProperties2"));
                if (!pfn_get_qf_props2) {
                    pfn_get_qf_props2 = reinterpret_cast<PFN_vkGetPhysicalDeviceQueueFamilyProperties2>(
                        vkGetInstanceProcAddr(vk_instance.instance, "vkGetPhysicalDeviceQueueFamilyProperties2KHR"));
                }
                if (pfn_get_qf_props2) {
                    uint32_t qf_count = 0;
                    pfn_get_qf_props2(static_cast<VkPhysicalDevice>(device->physical_device), &qf_count, nullptr);
                    if (qf_count > 0) {
                        std::vector<VkQueueFamilyProperties2> qf_props2(qf_count);
                        std::vector<VkQueueFamilyGlobalPriorityPropertiesKHR> qf_prio_props(qf_count);
                        for (uint32_t qfi = 0; qfi < qf_count; ++qfi) {
                            qf_prio_props[qfi] = {};
                            qf_prio_props[qfi].sType = VK_STRUCTURE_TYPE_QUEUE_FAMILY_GLOBAL_PRIORITY_PROPERTIES_KHR;
                            qf_prio_props[qfi].pNext = nullptr;
                            qf_props2[qfi] = {};
                            qf_props2[qfi].sType = VK_STRUCTURE_TYPE_QUEUE_FAMILY_PROPERTIES_2;
                            qf_props2[qfi].pNext = &qf_prio_props[qfi];
                        }
                        pfn_get_qf_props2(static_cast<VkPhysicalDevice>(device->physical_device), &qf_count, qf_props2.data());
                        for (uint32_t qfi = 0; qfi < qf_count && qfi < qf_supports_low.size(); ++qfi) {
                            if (qf_prio_props[qfi].priorityCount > 0) {
                                bool has_low = false;
                                const uint32_t n_prio = std::min<uint32_t>(
                                    qf_prio_props[qfi].priorityCount, VK_MAX_GLOBAL_PRIORITY_SIZE_KHR);
                                for (uint32_t pi = 0; pi < n_prio; ++pi) {
                                    if (qf_prio_props[qfi].priorities[pi] == VK_QUEUE_GLOBAL_PRIORITY_LOW_KHR) {
                                        has_low = true;
                                        break;
                                    }
                                }
                                qf_supports_low[qfi] = has_low;
                            }
                        }
                    }
                }
                for (auto & qci : device_queue_create_infos) {
                    if (qci.queueFamilyIndex < qf_supports_low.size() && qf_supports_low[qci.queueFamilyIndex]) {
                        qci.pNext = &low_global_prio_info;
                        low_global_priority_chained = true;
                    }
                }
                if (low_global_priority_chained) {
                    low_prio_ext_idx = device_extensions.size();
                    device_extensions.push_back(VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME);
                } else {
                    GGML_LOG_INFO("ggml_vulkan: %s VK_QUEUE_GLOBAL_PRIORITY_LOW_KHR not advertised on compute/transfer queue families\n",
                                  device->name.c_str());
                }
            }
        }
#else
        (void) global_priority_support;
#endif

        device_create_info
            .setFlags(vk::DeviceCreateFlags())
            .setQueueCreateInfos(device_queue_create_infos)
            .setPEnabledExtensionNames(device_extensions);
        device_create_info.setPNext(&device_features2);
        if (low_global_priority_chained) {
            try {
                device->device = device->physical_device.createDevice(device_create_info);
                GGML_LOG_INFO("ggml_vulkan: %s enabled VK_QUEUE_GLOBAL_PRIORITY_LOW_KHR (%zu queue create infos)\n",
                              device->name.c_str(), device_queue_create_infos.size());
            } catch (const std::exception & e) {
                GGML_LOG_WARN("ggml_vulkan: %s VK_QUEUE_GLOBAL_PRIORITY_LOW_KHR rejected (%s), falling back to default queue priority\n",
                              device->name.c_str(), e.what());
                for (auto & qci : device_queue_create_infos) {
                    qci.pNext = nullptr;
                }
                if (low_prio_ext_idx < device_extensions.size()) {
                    device_extensions.erase(device_extensions.begin() + static_cast<ptrdiff_t>(low_prio_ext_idx));
                }
                device_create_info
                    .setQueueCreateInfos(device_queue_create_infos)
                    .setPEnabledExtensionNames(device_extensions);
                device->device = device->physical_device.createDevice(device_create_info);
            }
        } else {
            device->device = device->physical_device.createDevice(device_create_info);
        }]=])

    _koma_vk_replace_unique(_content "${_anchor_create_dev}" "${_replace_create_dev}" "createDevice_low_priority" "${target_file}")

    # 3. ARM Mali (0x13b5) mobile flops_cap + GGML_VK_MAX_GFLOPS_PER_SUBMIT override
    set(_anchor_flops [=[    uint64_t flops_cap = 200'000'000'000ULL;

    // On weaker AMD GPUs larger submissions can hit a driver timeout, submit more often to avoid this
    if (ctx->device->vendor_id == VK_VENDOR_ID_AMD && ctx->device->shader_core_count > 0) {
        if (ctx->device->architecture == AMD_GCN && ctx->device->shader_core_count < 32) {
            flops_cap = 500'000'000ULL * ctx->device->shader_core_count;
        } else if (ctx->device->architecture != AMD_GCN && ctx->device->shader_core_count < 24) {
            flops_cap = 2'000'000'000ULL * ctx->device->shader_core_count;
        }
    }
    // small graphs gain nothing from splitting, each submit costs CPU time
    uint64_t flops_per_submit = ctx->last_total_flops < 1'000'000'000ULL ? 0 :
        std::clamp(ctx->last_total_flops / 40u, std::min<uint64_t>(100'000'000ULL, flops_cap), flops_cap);

    auto const submit_after = [&](int start, int end) {
        if (ctx->device->serialize_submissions) {
            try {
                auto res = ctx->device->device.waitForFences({ ctx->fence }, true, UINT64_MAX);
                if (res != vk::Result::eSuccess) {
                    GGML_LOG_ERROR("ggml_vulkan: waitForFences error during serialized submission\n");
                    throw vk::SystemError(vk::make_error_code(res), "ggml_vulkan: waitForFences during serialized submission");
                }
            } catch (vk::DeviceLostError &) {
                ggml_vk_print_device_fault_info(ctx->device);
                GGML_LOG_ERROR("ggml_vulkan: device lost on %s waiting for submission (nodes %d to %d):\n",
                        ctx->device->name.c_str(), start, end);
                ggml_vk_print_node_list(cgraph, start, end);
                throw;
            }
            ctx->device->device.resetFences({ ctx->fence });
            ctx->submit_pending = false;
            ctx->device->diag_cgraph = cgraph;
            ctx->device->diag_prev_start = start;
            ctx->device->diag_prev_end = end;
        }
        first_node_in_batch = true;
        submitted_nodes = 0;
        batch_flops = 0;
        if (submit_count < 3) {
            flops_per_submit *= 2;
        }
        submit_count++;
    };]=])

    set(_replace_flops [=[    uint64_t flops_cap = 200'000'000'000ULL;

    // On weaker AMD GPUs larger submissions can hit a driver timeout, submit more often to avoid this
    if (ctx->device->vendor_id == VK_VENDOR_ID_AMD && ctx->device->shader_core_count > 0) {
        if (ctx->device->architecture == AMD_GCN && ctx->device->shader_core_count < 32) {
            flops_cap = 500'000'000ULL * ctx->device->shader_core_count;
        } else if (ctx->device->architecture != AMD_GCN && ctx->device->shader_core_count < 24) {
            flops_cap = 2'000'000'000ULL * ctx->device->shader_core_count;
        }
    }
    // ARM Mali (0x13b5) shares a single GPU queue with Android SurfaceFlinger/HWUI;
    // cap per-submit work to ~2 GFLOP by default (overridable via GGML_VK_MAX_GFLOPS_PER_SUBMIT)
    // so each Vulkan submit finishes in a few ms and never stalls 120Hz UI.
    bool custom_flops_cap = false;
    if (ctx->device->vendor_id == 0x13b5u) {
        flops_cap = 2'000'000'000ULL;
        custom_flops_cap = true;
    }
    static const uint64_t env_flops_cap = []() -> uint64_t {
        const char * env = getenv("GGML_VK_MAX_GFLOPS_PER_SUBMIT");
        if (env != nullptr && env[0] != '\0') {
            char * end = nullptr;
            const double gflops = strtod(env, &end);
            if (end != env && std::isfinite(gflops) && gflops > 0.0) {
                const double clamped = std::clamp(gflops, 0.01, 1000000.0);
                return static_cast<uint64_t>(clamped * 1e9);
            }
        }
        return 0ULL;
    }();
    if (env_flops_cap > 0ULL) {
        flops_cap = env_flops_cap;
        custom_flops_cap = true;
    }
    if (custom_flops_cap) {
        static std::once_flag logged_cap;
        std::call_once(logged_cap, [&]() {
            GGML_LOG_INFO("ggml_vulkan: %s mobile flops_cap=%.2f GFLOP/submit (max_nodes=%u)\n",
                          ctx->device->name.c_str(), double(flops_cap) / 1e9, ctx->device->max_nodes_per_submit);
        });
    }
    // small graphs gain nothing from splitting, each submit costs CPU time
    uint64_t flops_per_submit = ctx->last_total_flops < 1'000'000'000ULL
        ? (custom_flops_cap ? flops_cap : 0ULL)
        : std::clamp(ctx->last_total_flops / 40u, std::min<uint64_t>(100'000'000ULL, flops_cap), flops_cap);

    auto const submit_after = [&](int start, int end) {
        if (ctx->device->serialize_submissions) {
            try {
                auto res = ctx->device->device.waitForFences({ ctx->fence }, true, UINT64_MAX);
                if (res != vk::Result::eSuccess) {
                    GGML_LOG_ERROR("ggml_vulkan: waitForFences error during serialized submission\n");
                    throw vk::SystemError(vk::make_error_code(res), "ggml_vulkan: waitForFences during serialized submission");
                }
            } catch (vk::DeviceLostError &) {
                ggml_vk_print_device_fault_info(ctx->device);
                GGML_LOG_ERROR("ggml_vulkan: device lost on %s waiting for submission (nodes %d to %d):\n",
                        ctx->device->name.c_str(), start, end);
                ggml_vk_print_node_list(cgraph, start, end);
                throw;
            }
            ctx->device->device.resetFences({ ctx->fence });
            ctx->submit_pending = false;
            ctx->device->diag_cgraph = cgraph;
            ctx->device->diag_prev_start = start;
            ctx->device->diag_prev_end = end;
        }
        first_node_in_batch = true;
        submitted_nodes = 0;
        batch_flops = 0;
        if (submit_count < 3) {
            flops_per_submit = custom_flops_cap
                ? std::min(flops_per_submit * 2, flops_cap)
                : (flops_per_submit * 2);
        }
        submit_count++;
    };]=])

    _koma_vk_replace_unique(_content "${_anchor_flops}" "${_replace_flops}" "ggml_vk_graph_compute_flops_cap" "${target_file}")

    file(WRITE "${target_file}" "${_content}")
    message(STATUS "koma_patch_ggml_vulkan: applied Koma Vulkan responsiveness & thermal patch to ${target_file}")
endfunction()

if(CMAKE_SCRIPT_MODE_FILE AND DEFINED TARGET_FILE)
    koma_patch_ggml_vulkan("${TARGET_FILE}")
endif()
