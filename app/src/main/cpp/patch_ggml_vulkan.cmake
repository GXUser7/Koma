# Idempotent CMake patcher for llama.cpp's ggml-vulkan.cpp (pinned v1.1.1, patch V3).
# Applies Android/Mali responsiveness, thermal, and small-batch prefill fixes:
#   1. GGML_VK_NO_SPIN_WAIT: blocking vkWaitForFences instead of 100% CPU busy-spin in ggml_vk_wait_for_fence().
#   2. GGML_VK_LOW_PRIORITY: VK_KHR_global_priority + VK_QUEUE_GLOBAL_PRIORITY_LOW_KHR on compute/transfer queues
#      (verified via ext_props + VkQueueFamilyGlobalPriorityPropertiesKHR, with safe fallback if vkCreateDevice rejects it).
#   3. ARM Mali (vendor_id == 0x13b5) mobile flops_cap (~2 GFLOP/submit, overridable via GGML_VK_MAX_GFLOPS_PER_SUBMIT)
#      so Vulkan submits never starve Android SurfaceFlinger/HWUI on shared mobile GPU queues.
#   4. ARM Mali small-batch prefill optimization (V2 -> V3):
#      - Chunked mul_mat_vec (<=8 cols/slice) for quantized GEMM at 9 <= N <= 32 when !coopmat && !int_dot
#        (avoids mul_mm's 64x-128x Q4_K/Q6_K redundant superblock/scale reloads; overridable via
#        GGML_VK_MALI_MV_MAX_N and GGML_VK_MALI_MV_CHUNK).
#      - Roll mul_mm BK compute loop on Mali (works even on NDK VK_HEADER_VERSION < 287; GGML_VK_MALI_ROLL_BK).
#      - Disable Mali mul_mat_l (avoids 64-reg file spill); keep upstream s_warptile by default
#        (GGML_VK_MALI_TUNE_S_TILE defaults to 0 after Pixel 9 Mali-G715 A/B showed +20% mul_mm regression when 1;
#        GGML_VK_MALI_DISABLE_S_TILE defaults to 0).
#      - Log Vulkan device capabilities & Mali prefill tuning once during device init.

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

    set(_marker_v1 "/* KOMA_VULKAN_PATCH_V1 */")
    set(_marker_v2 "/* KOMA_VULKAN_PATCH_V2 */")
    set(_marker_v3 "/* KOMA_VULKAN_PATCH_V3 */")
    string(FIND "${_content}" "${_marker_v1}" _has_v1)
    string(FIND "${_content}" "${_marker_v2}" _has_v2)
    string(FIND "${_content}" "${_marker_v3}" _has_v3)
    string(FIND "${_content}" "GGML_VK_NO_SPIN_WAIT" _has_no_spin)
    string(FIND "${_content}" "GGML_VK_LOW_PRIORITY" _has_low_prio)
    string(FIND "${_content}" "GGML_VK_MAX_GFLOPS_PER_SUBMIT" _has_flops_cap)
    string(FIND "${_content}" "GGML_VK_MALI_MV_MAX_N" _has_mali_mv)
    string(FIND "${_content}" "GGML_VK_MALI_ROLL_BK" _has_mali_roll)
    string(FIND "${_content}" "GGML_VK_MALI_TUNE_S_TILE" _has_mali_tile)

    set(_v1_complete FALSE)
    if(NOT _has_no_spin EQUAL -1 AND NOT _has_low_prio EQUAL -1 AND NOT _has_flops_cap EQUAL -1)
        set(_v1_complete TRUE)
    endif()
    set(_v1_any FALSE)
    if(NOT _has_no_spin EQUAL -1 OR NOT _has_low_prio EQUAL -1 OR NOT _has_flops_cap EQUAL -1)
        set(_v1_any TRUE)
    endif()

    set(_v2_complete FALSE)
    if(NOT _has_mali_mv EQUAL -1 AND NOT _has_mali_roll EQUAL -1 AND NOT _has_mali_tile EQUAL -1)
        set(_v2_complete TRUE)
    endif()
    set(_v2_any FALSE)
    if(NOT _has_mali_mv EQUAL -1 OR NOT _has_mali_roll EQUAL -1 OR NOT _has_mali_tile EQUAL -1)
        set(_v2_any TRUE)
    endif()

    if(NOT _has_v3 EQUAL -1 AND _has_v2 EQUAL -1 AND _has_v1 EQUAL -1 AND _v1_complete AND _v2_complete)
        message(STATUS "koma_patch_ggml_vulkan: already patched (V3) (${target_file})")
        return()
    endif()

    if(NOT _has_v2 EQUAL -1 AND _has_v3 EQUAL -1 AND _has_v1 EQUAL -1 AND _v1_complete AND _v2_complete)
        _koma_vk_replace_unique(_content "${_marker_v2}" "${_marker_v3}" "upgrade_marker_v2_to_v3" "${target_file}")
        _koma_vk_replace_unique(_content
            [=[static const bool enabled = ggml_vk_mali_env_flag("GGML_VK_MALI_TUNE_S_TILE", true);]=]
            [=[static const bool enabled = ggml_vk_mali_env_flag("GGML_VK_MALI_TUNE_S_TILE", false);]=]
            "upgrade_v2_to_v3_tune_s_default" "${target_file}")
        _koma_vk_replace_unique(_content
            [=["ggml_vulkan: %s mali-prefill-v2: mv_max_n=%u]=]
            [=["ggml_vulkan: %s mali-prefill-v3: mv_max_n=%u]=]
            "upgrade_v2_to_v3_log_tag" "${target_file}")
        file(WRITE "${target_file}" "${_content}")
        message(STATUS "koma_patch_ggml_vulkan: upgraded Koma Vulkan patch V2 -> V3 in ${target_file}")
        return()
    endif()

    set(_upgrade_from_v1 FALSE)
    if(NOT _has_v1 EQUAL -1 AND _has_v2 EQUAL -1 AND _has_v3 EQUAL -1 AND _v1_complete AND NOT _v2_any)
        set(_upgrade_from_v1 TRUE)
    elseif(NOT _has_v1 EQUAL -1 OR NOT _has_v2 EQUAL -1 OR NOT _has_v3 EQUAL -1 OR _v1_any OR _v2_any)
        message(FATAL_ERROR "koma_patch_ggml_vulkan: partial patch state detected in ${target_file}; clean _deps/llama_src-src and reconfigure")
    endif()

    if(_upgrade_from_v1)
        _koma_vk_replace_unique(_content "${_marker_v1}" "${_marker_v3}" "upgrade_marker_v1_to_v3" "${target_file}")
    else()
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

    set(_replace_fence [=[/* KOMA_VULKAN_PATCH_V3 */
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
    endif()

    # 4a. ARM Mali prefill tuning helpers (shared across pipeline creation, shader load, device init, and mul_mat)
    set(_anchor_mali_helpers [=[    // set DontUnroll instead of Unroll
    out.assign(code, code + word_count);
    out[bk->header + 3] = spv::LoopControlDontUnrollMask;
    return true;
}

// Grid tables of the IQ1/IQ2/IQ3 types, read by the shaders at IQ_GRID_BINDING.]=])

    set(_replace_mali_helpers [=[    // set DontUnroll instead of Unroll
    out.assign(code, code + word_count);
    out[bk->header + 3] = spv::LoopControlDontUnrollMask;
    return true;
}

static constexpr uint32_t KOMA_VK_VENDOR_ID_ARM = 0x13b5u;

static bool ggml_vk_mali_env_flag(const char * name, bool default_val) {
    const char * env = getenv(name);
    if (env == nullptr || env[0] == '\0') {
        return default_val;
    }
    return strcmp(env, "0") != 0;
}

static bool ggml_vk_mali_roll_bk_enabled() {
    static const bool enabled = ggml_vk_mali_env_flag("GGML_VK_MALI_ROLL_BK", true);
    return enabled;
}

static bool ggml_vk_mali_tune_s_tile_enabled() {
    static const bool enabled = ggml_vk_mali_env_flag("GGML_VK_MALI_TUNE_S_TILE", false);
    return enabled;
}

static bool ggml_vk_mali_disable_s_tile_enabled() {
    static const bool enabled = ggml_vk_mali_env_flag("GGML_VK_MALI_DISABLE_S_TILE", false);
    return enabled;
}

static uint32_t ggml_vk_mali_mv_max_n(const vk_device & device) {
    if (device->vendor_id != KOMA_VK_VENDOR_ID_ARM) {
        return 0u;
    }
    static const int env_val = []() -> int {
        const char * env = getenv("GGML_VK_MALI_MV_MAX_N");
        if (env != nullptr && env[0] != '\0') {
            char * end = nullptr;
            const long v = strtol(env, &end, 10);
            if (end != env && *end == '\0' && v >= 0) {
                return static_cast<int>(std::clamp<long>(v, 0L, 256L));
            }
        }
        return -1;
    }();
    if (env_val >= 0) {
        return static_cast<uint32_t>(env_val);
    }
    if (!device->coopmat_support && !device->coopmat2 && !device->integer_dot_product) {
        return 32u;
    }
    return 0u;
}

static uint32_t ggml_vk_mali_mv_chunk() {
    static const uint32_t chunk = []() -> uint32_t {
        const char * env = getenv("GGML_VK_MALI_MV_CHUNK");
        if (env != nullptr && env[0] != '\0') {
            char * end = nullptr;
            const long v = strtol(env, &end, 10);
            if (end != env && *end == '\0' && v >= 1) {
                return static_cast<uint32_t>(std::clamp<long>(v, 1L, static_cast<long>(mul_mat_vec_max_cols)));
            }
        }
        return mul_mat_vec_max_cols;
    }();
    return chunk;
}

// Grid tables of the IQ1/IQ2/IQ3 types, read by the shaders at IQ_GRID_BINDING.]=])

    _koma_vk_replace_unique(_content "${_anchor_mali_helpers}" "${_replace_mali_helpers}" "mali_prefill_helpers" "${target_file}")

    # 4b. Roll mul_mm BK compute loop on ARM Mali (ungated from VK_HEADER_VERSION >= 287 since NDK 28.2 is 275)
    set(_anchor_roll_bk [=[#if VK_HEADER_VERSION >= 287
    // Roll the mul_mm BK loop on Asahi Linux. Skip bf16 and the mul_mmq pipelines.
    if (device->driver_id == vk::DriverId::eMesaHoneykrisp &&
        pipeline->name.rfind("matmul", 0) == 0 &&
        pipeline->name.find("bf16") == std::string::npos &&
        pipeline->name.find("q8_1") == std::string::npos) {
        const uint32_t * src   = spirv.empty() ? reinterpret_cast<const uint32_t *>(spv_data) : spirv.data();
        size_t           src_n = spirv.empty() ? spv_size / sizeof(uint32_t) : spirv.size();
        std::vector<uint32_t> rolled;
        if (ggml_vk_roll_bk_loop(src, src_n, rolled)) {
            spirv = std::move(rolled);
            shader_module_create_info = vk::ShaderModuleCreateInfo({}, spirv.size() * sizeof(uint32_t), spirv.data());
        }
    }
#endif]=])

    set(_replace_roll_bk [=[    // Roll the mul_mm BK loop on Asahi Linux and ARM Mali (reduces Valhall 64-reg spill & I-cache thrash).
    // Skip bf16 and the mul_mmq pipelines.
    bool should_roll_bk = false;
#if VK_HEADER_VERSION >= 287
    if (device->driver_id == vk::DriverId::eMesaHoneykrisp) {
        should_roll_bk = true;
    }
#endif
    if (device->vendor_id == KOMA_VK_VENDOR_ID_ARM && ggml_vk_mali_roll_bk_enabled()) {
        should_roll_bk = true;
    }
    if (should_roll_bk &&
        pipeline->name.rfind("matmul", 0) == 0 &&
        pipeline->name.find("bf16") == std::string::npos &&
        pipeline->name.find("q8_1") == std::string::npos) {
        const uint32_t * src   = spirv.empty() ? reinterpret_cast<const uint32_t *>(spv_data) : spirv.data();
        size_t           src_n = spirv.empty() ? spv_size / sizeof(uint32_t) : spirv.size();
        std::vector<uint32_t> rolled;
        if (ggml_vk_roll_bk_loop(src, src_n, rolled)) {
            spirv = std::move(rolled);
            shader_module_create_info = vk::ShaderModuleCreateInfo({}, spirv.size() * sizeof(uint32_t), spirv.data());
        }
    }]=])

    _koma_vk_replace_unique(_content "${_anchor_roll_bk}" "${_replace_roll_bk}" "mali_roll_bk_loop" "${target_file}")

    # 4c. ARM Mali 4-warp s_warptile / s_warptile_mmq tuning (halves FP16 acc regs 16->8 & load_a unroll depth)
    set(_anchor_mali_stile [=[        } else if (device->vendor_id == VK_VENDOR_ID_QUALCOMM && device->coopmat_support) {
            m_warptile     = { 64, 64, 64, 16, 64, 64, 1, tm_l, tn_l, tk_l, 64 };
            m_warptile_mmq = { 64, 64, 64, 32, 64, 64, 1, tm_m, tn_m, tk_m, 64 };
        }]=])

    set(_replace_mali_stile [=[        } else if (device->vendor_id == VK_VENDOR_ID_QUALCOMM && device->coopmat_support) {
            m_warptile     = { 64, 64, 64, 16, 64, 64, 1, tm_l, tn_l, tk_l, 64 };
            m_warptile_mmq = { 64, 64, 64, 32, 64, 64, 1, tm_m, tn_m, tk_m, 64 };
        } else if (device->vendor_id == KOMA_VK_VENDOR_ID_ARM && !device->coopmat_support &&
                   device->subgroup_size == 16 && ggml_vk_mali_tune_s_tile_enabled()) {
            // ARM Mali Valhall (subgroup_size=16, 64-reg file): 4 warps/WG (BLOCK_SIZE=64) with WN=16
            // (WNITER=2 vs 4), halving FP16 accumulators (16->8 regs) and load_a_to_shmem unroll depth.
            s_warptile     = { 64, 32, 32, 16, 16, 16, 2, 2, 2, 1, 16 };
            s_warptile_mmq = { 64, 32, 32, 32, 16, 16, 2, 2, 2, 1, 16 };
        }]=])

    _koma_vk_replace_unique(_content "${_anchor_mali_stile}" "${_replace_mali_stile}" "mali_tune_s_warptile" "${target_file}")

    # 4d. ARM Mali mul_mat tile enable mask (disable mul_mat_l like Qualcomm/Samsung/Apple)
    set(_anchor_mali_tiles [=[            case VK_VENDOR_ID_SAMSUNG:
                device->mul_mat_l[i] = false;
                device->mul_mat_m[i] = true;
                device->mul_mat_s[i] = true;
                device->mul_mat_id_l[i] = false;
                device->mul_mat_id_m[i] = true;
                device->mul_mat_id_s[i] = true;
                break;
#endif]=])

    set(_replace_mali_tiles [=[            case VK_VENDOR_ID_SAMSUNG:
                device->mul_mat_l[i] = false;
                device->mul_mat_m[i] = true;
                device->mul_mat_s[i] = true;
                device->mul_mat_id_l[i] = false;
                device->mul_mat_id_m[i] = true;
                device->mul_mat_id_s[i] = true;
                break;
            case KOMA_VK_VENDOR_ID_ARM: {
                const bool allow_s = !ggml_vk_mali_disable_s_tile_enabled();
                device->mul_mat_l[i] = false;
                device->mul_mat_m[i] = true;
                device->mul_mat_s[i] = allow_s;
                device->mul_mat_id_l[i] = false;
                device->mul_mat_id_m[i] = true;
                device->mul_mat_id_s[i] = allow_s;
                break;
            }
#endif]=])

    _koma_vk_replace_unique(_content "${_anchor_mali_tiles}" "${_replace_mali_tiles}" "mali_tile_enable_mask" "${target_file}")

    # 4e. Log Vulkan device capabilities & Mali prefill tuning once at device initialization
    set(_anchor_dev_log [=[        ggml_vk_load_shaders(device);

        // Prefer a dedicated transfer queue on AMD dGPUs (non-GCN) when graphics queue use is disabled.]=])

    set(_replace_dev_log [=[        ggml_vk_load_shaders(device);

        GGML_LOG_INFO(
            "ggml_vulkan: %s caps: vendor=0x%x fp16=%d sg=%u shmem=%uKB coopmat=%d int_dot=%d q4k_tiles=(s=%d,m=%d,l=%d)\n",
            device->name.c_str(),
            device->vendor_id,
            device->fp16 ? 1 : 0,
            device->subgroup_size,
            device->properties.limits.maxComputeSharedMemorySize / 1024u,
            device->coopmat_support ? 1 : 0,
            device->integer_dot_product ? 1 : 0,
            device->mul_mat_s[GGML_TYPE_Q4_K] ? 1 : 0,
            device->mul_mat_m[GGML_TYPE_Q4_K] ? 1 : 0,
            device->mul_mat_l[GGML_TYPE_Q4_K] ? 1 : 0);
        if (device->vendor_id == KOMA_VK_VENDOR_ID_ARM) {
            GGML_LOG_INFO(
                "ggml_vulkan: %s mali-prefill-v3: mv_max_n=%u mv_chunk=%u roll_bk=%d tune_s=%d disable_s=%d\n",
                device->name.c_str(),
                ggml_vk_mali_mv_max_n(device),
                ggml_vk_mali_mv_chunk(),
                ggml_vk_mali_roll_bk_enabled() ? 1 : 0,
                ggml_vk_mali_tune_s_tile_enabled() ? 1 : 0,
                ggml_vk_mali_disable_s_tile_enabled() ? 1 : 0);
        }

        // Prefer a dedicated transfer queue on AMD dGPUs (non-GCN) when graphics queue use is disabled.]=])

    _koma_vk_replace_unique(_content "${_anchor_dev_log}" "${_replace_dev_log}" "mali_device_caps_log" "${target_file}")

    # 4f. ARM Mali small-N (9 <= N <= 32) quantized GEMM via chunked mul_mat_vec (<= 8 cols/slice)
    set(_anchor_mul_mat [=[    // mul_mat_vec supports batching ne12*ne13 when ne11==1, or treating ne11 as the batch size (up to four)
    // when ne12 and ne13 are one.
    } else if ((dst->ne[1] == 1 || (dst->ne[1] <= ggml_vk_mul_mat_vec_max_cols(ctx->device) && src1->ne[2] * src1->ne[3] == 1)) &&
               (src0->type == GGML_TYPE_F32 || src0->type == GGML_TYPE_F16 || src0->type == GGML_TYPE_BF16 || src0->type == GGML_TYPE_F8_E4M3 || ggml_is_quantized(src0->type))) {
        ggml_vk_mul_mat_vec_q_f16(ctx, subctx, cgraph, node_idx);
        folded = ggml_vk_mat_vec_folds_weight_scale(dst->src[2]);
    } else {
        ggml_vk_mul_mat_q_f16(ctx, subctx, src0, src1, dst, false);
    }]=])

    set(_replace_mul_mat [=[    // mul_mat_vec supports batching ne12*ne13 when ne11==1, or treating ne11 as the batch size (up to eight)
    // when ne12 and ne13 are one.
    } else if ((dst->ne[1] == 1 || (dst->ne[1] <= ggml_vk_mul_mat_vec_max_cols(ctx->device) && src1->ne[2] * src1->ne[3] == 1)) &&
               (src0->type == GGML_TYPE_F32 || src0->type == GGML_TYPE_F16 || src0->type == GGML_TYPE_BF16 || src0->type == GGML_TYPE_F8_E4M3 || ggml_is_quantized(src0->type))) {
        ggml_vk_mul_mat_vec_q_f16(ctx, subctx, cgraph, node_idx);
        folded = ggml_vk_mat_vec_folds_weight_scale(dst->src[2]);
    } else {
        // ARM Mali small-batch prefill optimization (9 <= N <= 32 when !coopmat && !int_dot):
        // mul_mm reloads Q4_K/Q6_K superblock scales 64x-128x redundantly into shared memory, whereas
        // mul_mat_vec unpacks each 256-weight superblock once per 16 threads and reuses it across up to
        // 8 tokens in registers. Split N into aligned <=8-col slices of mul_mat_vec with zero extra graph passes.
        bool handled_mali_chunked = false;
        const uint32_t mali_mv_max_n = ggml_vk_mali_mv_max_n(ctx->device);
        const uint32_t mali_mv_chunk = ggml_vk_mali_mv_chunk();
        const uint32_t base_max_cols = ggml_vk_mul_mat_vec_max_cols(ctx->device);
        const size_t min_align = ctx->device->properties.limits.minStorageBufferOffsetAlignment;
        if (mali_mv_max_n > base_max_cols &&
            ctx->num_additional_fused_ops == 0 &&
            dst->src[2] == nullptr &&
            dst->type == GGML_TYPE_F32 &&
            (src1->type == GGML_TYPE_F32 || src1->type == GGML_TYPE_F16) &&
            ggml_is_quantized(src0->type) &&
            src0->ne[2] == 1 && src0->ne[3] == 1 &&
            src1->ne[2] == 1 && src1->ne[3] == 1 &&
            dst->ne[1] == src1->ne[1] &&
            dst->ne[1] > static_cast<int64_t>(base_max_cols) &&
            dst->ne[1] <= static_cast<int64_t>(mali_mv_max_n) &&
            ggml_vk_dim01_contiguous(src0) &&
            ggml_vk_dim01_contiguous(src1) &&
            ggml_is_contiguous(dst) &&
            get_misalign_bytes(ctx, src0) == 0 &&
            get_misalign_bytes(ctx, src1) == 0 &&
            get_misalign_bytes(ctx, dst) == 0 &&
            (static_cast<size_t>(mali_mv_chunk) * src1->nb[1]) % min_align == 0 &&
            (static_cast<size_t>(mali_mv_chunk) * dst->nb[1]) % min_align == 0) {
            for (int64_t col_off = 0; col_off < dst->ne[1]; col_off += mali_mv_chunk) {
                const int64_t cur_cols = std::min<int64_t>(mali_mv_chunk, dst->ne[1] - col_off);
                const size_t src1_byte_off = static_cast<size_t>(col_off) * src1->nb[1];
                const size_t dst_byte_off  = static_cast<size_t>(col_off) * dst->nb[1];

                ggml_tensor src1_chunk = *src1;
                src1_chunk.view_src  = src1->view_src ? src1->view_src : src1;
                src1_chunk.view_offs = src1->view_offs + src1_byte_off;
                src1_chunk.data      = static_cast<uint8_t *>(src1->data) + src1_byte_off;
                src1_chunk.ne[1]     = cur_cols;
                src1_chunk.nb[2]     = static_cast<size_t>(cur_cols) * src1->nb[1];
                src1_chunk.nb[3]     = src1_chunk.nb[2];

                ggml_tensor dst_chunk = *dst;
                dst_chunk.view_src   = dst->view_src ? dst->view_src : dst;
                dst_chunk.view_offs  = dst->view_offs + dst_byte_off;
                dst_chunk.data       = static_cast<uint8_t *>(dst->data) + dst_byte_off;
                dst_chunk.ne[1]      = cur_cols;
                dst_chunk.nb[2]      = static_cast<size_t>(cur_cols) * dst->nb[1];
                dst_chunk.nb[3]      = dst_chunk.nb[2];
                dst_chunk.src[1]     = &src1_chunk;

                ggml_tensor * chunk_node = &dst_chunk;
                ggml_cgraph chunk_graph = {};
                chunk_graph.n_nodes = 1;
                chunk_graph.nodes = &chunk_node;

                ggml_vk_mul_mat_vec_q_f16(ctx, subctx, &chunk_graph, 0);
                if (ctx->prealloc_y_last_tensor_used == &src1_chunk) {
                    ctx->prealloc_y_last_tensor_used = nullptr;
                }
            }
            handled_mali_chunked = true;
        }
        if (!handled_mali_chunked) {
            ggml_vk_mul_mat_q_f16(ctx, subctx, src0, src1, dst, false);
        }
    }]=])

    _koma_vk_replace_unique(_content "${_anchor_mul_mat}" "${_replace_mul_mat}" "mali_small_n_chunked_mul_mat_vec" "${target_file}")

    file(WRITE "${target_file}" "${_content}")
    if(_upgrade_from_v1)
        message(STATUS "koma_patch_ggml_vulkan: upgraded Koma Vulkan patch V1 -> V3 in ${target_file}")
    else()
        message(STATUS "koma_patch_ggml_vulkan: applied Koma Vulkan V3 responsiveness, thermal & Mali prefill patch to ${target_file}")
    endif()
endfunction()

if(CMAKE_SCRIPT_MODE_FILE AND DEFINED TARGET_FILE)
    koma_patch_ggml_vulkan("${TARGET_FILE}")
endif()
