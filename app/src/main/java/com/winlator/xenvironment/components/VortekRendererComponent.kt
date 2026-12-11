package com.winlator.xenvironment.components

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer
import android.system.Os
import android.system.OsConstants
import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

class VortekOptions {
    @JvmField var exposedDeviceExtensions: Array<String> = arrayOf(
        "VK_KHR_swapchain",
        "VK_KHR_push_descriptor",
        "VK_EXT_robustness2",
        "VK_EXT_vertex_attribute_divisor",
        "VK_EXT_vertex_input_dynamic_state",
        "VK_EXT_custom_border_color",
        "VK_EXT_depth_clip_control",
        "VK_EXT_depth_clip_enable",
        "VK_EXT_depth_range_unrestricted",
        "VK_EXT_extended_dynamic_state",
        "VK_EXT_extended_dynamic_state2",
        "VK_EXT_extended_dynamic_state3",
        "VK_EXT_color_write_enable",
        "VK_EXT_image_2d_view_of_3d",
        "VK_EXT_image_view_min_lod",
        "VK_EXT_primitive_topology_list_restart",
        "VK_EXT_provoking_vertex",
        "VK_EXT_shader_atomic_float",
        "VK_EXT_shader_atomic_float2",
        "VK_EXT_shader_stencil_export",
        "VK_EXT_texture_compression_astc_hdr",
        "VK_EXT_attachment_feedback_loop_layout",
        "VK_EXT_attachment_feedback_loop_dynamic_state",
        "VK_EXT_line_rasterization",
        "VK_EXT_index_type_uint8",
        "VK_EXT_4444_formats",
        "VK_EXT_transform_feedback",
        "VK_EXT_scalar_block_layout",
        "VK_EXT_descriptor_indexing",
        "VK_EXT_shader_viewport_index_layer",
        "VK_EXT_memory_budget",
        "VK_EXT_private_data",
        "VK_EXT_map_memory_placed",
        "VK_KHR_map_memory2",
        "VK_KHR_descriptor_update_template",
        "VK_KHR_dynamic_rendering",
        "VK_KHR_timeline_semaphore",
        "VK_KHR_buffer_device_address",
        "VK_KHR_synchronization2",
        "VK_KHR_copy_commands2",
        "VK_KHR_bind_memory2",
        "VK_KHR_get_memory_requirements2",
        "VK_KHR_dedicated_allocation",
        "VK_KHR_create_renderpass2",
        "VK_KHR_depth_stencil_resolve",
        "VK_KHR_image_format_list",
        "VK_KHR_imageless_framebuffer",
        "VK_KHR_driver_properties",
        "VK_KHR_maintenance1",
        "VK_KHR_maintenance2",
        "VK_KHR_maintenance3",
        "VK_KHR_maintenance4",
        "VK_KHR_maintenance8",
        "VK_KHR_compute_shader_derivatives",
        "VK_KHR_fragment_shader_barycentric",
        "VK_KHR_pipeline_executable_properties",
        "VK_KHR_sampler_ycbcr_conversion",
        "VK_KHR_shader_clock",
        "VK_KHR_shader_float_controls",
        "VK_KHR_spirv_1_4",
        "VK_KHR_shader_subgroup_extended_types",
        "VK_KHR_shader_non_semantic_info",
        "VK_KHR_8bit_storage",
        "VK_KHR_16bit_storage",
        "VK_KHR_storage_buffer_storage_class",
        "VK_KHR_uniform_buffer_standard_layout",
        "VK_KHR_workgroup_memory_explicit_layout",
        "VK_KHR_external_memory",
        "VK_KHR_external_memory_fd",
        "VK_KHR_external_semaphore",
        "VK_KHR_external_semaphore_fd"
    )
    @JvmField var vkMaxVersion: Int = (1 shl 22) or (3 shl 12)
    @JvmField var maxDeviceMemory: Short = 6144
    @JvmField var imageCacheSize: Short = 512
    @JvmField var resourceMemoryType: Byte = 0
}

class VortekRendererComponent(
    private val socketFile: File,
    private val nativeLibDir: String,
    private val turnipDriverPath: String?,
    private val surfaceWidth: Int = 1280,
    private val surfaceHeight: Int = 720,
    private val maxDeviceMemoryMb: Int = 6144,
    private val onLog: (String) -> Unit,
    private val onFrameReady: (Bitmap) -> Unit
) {
    companion object {
        private const val BACHATA_VORTEK_MAGIC = 0x4254564B
        private const val REQUEST_CODE_CREATE_CONTEXT = 1
        private const val REQUEST_CODE_SEND_EXTRA_DATA = 2
        private const val REQUEST_CODE_BACHATA_HANDSHAKE = 3

        var libsLoaded = false
            private set
        var loadError: String? = null
            private set

        init {
            try {
                System.loadLibrary("adrenotools")
                System.loadLibrary("winlator")
                System.loadLibrary("vortekrenderer")
                libsLoaded = true
            } catch (t: Throwable) {
                loadError = t.message
            }
        }
    }

    @Volatile
    private var running = false
    private var serverLocalSocket: LocalSocket? = null
    private var serverFd: FileDescriptor? = null
    private var serverThread: Thread? = null
    private val windowBuffers = ConcurrentHashMap<Int, HardwareBuffer>()
    private val bufferLock = Any()

    private external fun initVulkanWrapper(nativeLibraryDir: String, libvulkanPath: String?)
    private external fun createVkContext(clientFd: Int, options: VortekOptions): Long
    private external fun destroyVkContext(contextPtr: Long)
    private external fun handleExtraDataRequest(contextPtr: Long, requestId: Int, requestLength: Int): Boolean
    private external fun nativeGetHardwareBufferPtr(hardwareBuffer: HardwareBuffer): Long

    fun start() {
        if (!libsLoaded) {
            onLog("[Vortek] Native libraries missing: $loadError")
            return
        }
        stop()
        running = true

        if (socketFile.exists()) socketFile.delete()
        socketFile.parentFile?.mkdirs()

        val driverLabel = turnipDriverPath?.let { File(it).name } ?: "System Adreno Vulkan"
        onLog("[Vortek] Initializing Vulkan wrapper ($driverLabel)...")
        initVulkanWrapper(nativeLibDir, turnipDriverPath)

        val sock = LocalSocket()
        sock.bind(LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
        val fd = sock.fileDescriptor ?: throw IllegalStateException("Failed to get LocalSocket FD")
        Os.listen(fd, 4)
        serverLocalSocket = sock
        serverFd = fd
        onLog("[Vortek] Listening on ${socketFile.absolutePath}")

        serverThread = Thread({
            while (running) {
                try {
                    val clientFd = Os.accept(fd, null)
                    Thread({ handleClient(clientFd) }, "VortekClient").start()
                } catch (e: Exception) {
                    if (running) onLog("[Vortek] Accept ended: ${e.message}")
                    break
                }
            }
        }, "VortekServer").apply { start() }
    }

    private fun extractRawFd(fd: FileDescriptor): Int {
        val field = FileDescriptor::class.java.getDeclaredField("descriptor")
        field.isAccessible = true
        return field.getInt(fd)
    }

    private fun handleClient(clientFd: FileDescriptor) {
        var contextPtr = 0L
        try {
            val rawFd = extractRawFd(clientFd)
            val input = DataInputStream(FileInputStream(clientFd))
            val output = DataOutputStream(FileOutputStream(clientFd))
            val headerBuf = ByteArray(8)

            while (running) {
                input.readFully(headerBuf)
                val bb = ByteBuffer.wrap(headerBuf).order(ByteOrder.LITTLE_ENDIAN)
                val rawCode = bb.int
                val payloadLen = bb.int

                when {
                    rawCode == REQUEST_CODE_BACHATA_HANDSHAKE -> {
                        if (payloadLen > 0) {
                            val reqBytes = ByteArray(payloadLen)
                            input.readFully(reqBytes)
                        }
                        val resp = ByteBuffer.allocate(8 + 12).order(ByteOrder.LITTLE_ENDIAN)
                        resp.putInt(REQUEST_CODE_BACHATA_HANDSHAKE)
                        resp.putInt(12)
                        resp.putInt(BACHATA_VORTEK_MAGIC)
                        resp.putShort(1)
                        resp.putShort(0)
                        resp.putShort(0)
                        resp.putShort(0)
                        output.write(resp.array())
                        output.flush()
                        onLog("[Vortek] Handshake OK (BTVK v1.0)")
                    }
                    payloadLen < 0 || payloadLen > 64 * 1024 * 1024 -> {
                        onLog("[Vortek] Invalid payloadLen=$payloadLen, closing client cleanly")
                        break
                    }
                    rawCode == REQUEST_CODE_CREATE_CONTEXT -> {
                        if (payloadLen > 0) {
                            val skip = ByteArray(payloadLen)
                            input.readFully(skip)
                        }
                        if (contextPtr != 0L) {
                            try { destroyVkContext(contextPtr) } catch (_: Exception) {}
                            contextPtr = 0L
                        }
                        val opts = VortekOptions().apply { maxDeviceMemory = maxDeviceMemoryMb.coerceIn(1024, 16384).toShort() }
                        onLog("[Vortek] Exposing ${opts.exposedDeviceExtensions.size} PS4 Vulkan device extensions")
                        contextPtr = createVkContext(rawFd, opts)
                        onLog("[Vortek] VkContext created (ptr=0x${contextPtr.toString(16)})")
                        if (contextPtr == 0L) break
                    }
                    (rawCode ushr 16) == REQUEST_CODE_SEND_EXTRA_DATA -> {
                        val requestId = rawCode and 0xFFFF
                        if (contextPtr != 0L) {
                            val ok = handleExtraDataRequest(contextPtr, requestId, payloadLen)
                            if (!ok) {
                                onLog("[Vortek] ExtraData request=$requestId failed, stopping client loop")
                                break
                            }
                        } else if (payloadLen > 0) {
                            val discard = ByteArray(payloadLen)
                            input.readFully(discard)
                        }
                    }
                    else -> {
                        if (payloadLen > 0) {
                            val discard = ByteArray(payloadLen)
                            input.readFully(discard)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            if (contextPtr != 0L) {
                try { destroyVkContext(contextPtr) } catch (_: Exception) {}
            }
            try { Os.close(clientFd) } catch (_: Exception) {}
        }
    }

    @Suppress("unused")
    fun getWindowWidth(windowId: Int): Int = surfaceWidth

    @Suppress("unused")
    fun getWindowHeight(windowId: Int): Int = surfaceHeight

    @Suppress("unused")
    fun getWindowHardwareBuffer(windowId: Int, useHALPixelFormatBGRA8888: Boolean): Long {
        return synchronized(bufferLock) {
            try {
                val existing = windowBuffers[windowId]
                if (existing != null && !existing.isClosed) {
                    return@synchronized nativeGetHardwareBufferPtr(existing)
                }
                val w = surfaceWidth.coerceAtLeast(64)
                val h = surfaceHeight.coerceAtLeast(64)
                val usage = HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or
                    HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or
                    HardwareBuffer.USAGE_COMPOSER_OVERLAY or
                    HardwareBuffer.USAGE_CPU_READ_OFTEN
                val hb = HardwareBuffer.create(w, h, HardwareBuffer.RGBA_8888, 1, usage)
                windowBuffers[windowId] = hb
                onLog("[Vortek] AHB created win=$windowId (${w}x${h})")
                nativeGetHardwareBufferPtr(hb)
            } catch (t: Throwable) {
                onLog("[Vortek] getWindowHardwareBuffer error: ${t.message}")
                0L
            }
        }
    }

    @Suppress("unused")
    private var presentCount = 0

    fun updateWindowContent(windowId: Int) {
        presentCount++
        if (presentCount <= 3) onLog("[Vortek] updateWindowContent #$presentCount win=$windowId")
        val swBmp = synchronized(bufferLock) {
            try {
                val hb = windowBuffers[windowId] ?: run {
                    if (presentCount <= 3) onLog("[Vortek] updateWindowContent: no AHB for win=$windowId")
                    return
                }
                if (hb.isClosed) return
                val hwBmp = Bitmap.wrapHardwareBuffer(hb, ColorSpace.get(ColorSpace.Named.SRGB)) ?: run {
                    if (presentCount <= 3) onLog("[Vortek] wrapHardwareBuffer returned null")
                    return
                }
                val copy = hwBmp.copy(Bitmap.Config.ARGB_8888, false)
                hwBmp.recycle()
                copy
            } catch (t: Throwable) {
                onLog("[Vortek] updateWindowContent error: ${t.message}")
                null
            }
        }
        if (swBmp != null) {
            onFrameReady(swBmp)
        }
    }

    fun stop() {
        running = false
        serverLocalSocket?.let { try { it.close() } catch (_: Exception) {} }
        serverLocalSocket = null
        serverFd = null
        synchronized(bufferLock) {
            windowBuffers.values.forEach { try { if (!it.isClosed) it.close() } catch (_: Exception) {} }
            windowBuffers.clear()
        }
        if (socketFile.exists()) socketFile.delete()
    }
}
