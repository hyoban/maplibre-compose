package org.maplibre.compose.desktop.skiko

import java.awt.Component
import java.awt.Container
import java.awt.Window
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import javax.swing.SwingUtilities
import org.jetbrains.skia.DirectContext
import org.maplibre.compose.mlnffi.MlnFfiHostException

/**
 * Reaches into Compose Desktop's Skiko internals for the GPU objects it does not expose.
 *
 * Every reflective access in MapLibre Compose lives in this file.
 */
internal object SkikoReflection {
  // Cache metadata, never field values: Skiko replaces contexts during a window's lifetime.
  // ClassValue also lets a disposed class loader release its cached reflective members.
  private val fieldCache =
    object : ClassValue<ConcurrentHashMap<String, Field>>() {
      override fun computeValue(type: Class<*>) = ConcurrentHashMap<String, Field>()
    }

  const val SkiaLayerClass = "org.jetbrains.skiko.SkiaLayer"
  const val ComposeWindowClass = "androidx.compose.ui.awt.ComposeWindow"
  const val MetalRendererClass = "org.jetbrains.skiko.renderer.MetalRenderer"
  const val Direct3dRendererClass = "org.jetbrains.skiko.renderer.Direct3DRenderer"
  const val LinuxOpenGlRendererClass = "org.jetbrains.skiko.renderer.LinuxOpenGLRenderer"
  const val OpenGlRendererClass = "org.jetbrains.skiko.renderer.AbstractOpenGLRenderer"
  const val LinuxOpenGlRendererHelpersClass = "org.jetbrains.skiko.renderer.LinuxOpenGLRendererKt"
  const val AwtLinuxDrawingSurfaceHelpersClass = "org.jetbrains.skiko.AWTLinuxDrawingSurfaceKt"
  const val FrameDriverClass = "org.jetbrains.skiko.renderer.FrameDriver"
  const val FrameProducerClass = "org.jetbrains.skiko.renderer.FrameProducer"

  /** `SkiaLayer`'s internal accessor for the frame driver that owns its renderer. */
  const val SkiaLayerFrameDriver = "getFrameDriver\$org_jetbrains_skiko_skiko"

  /**
   * Skiko's Objective-C wrapper around the Metal device, and the selector on it that answers with
   * the `id<MTLDevice>` underneath. Neither is published API (Skiko's private `MetalDevice.h`), so
   * both are pinned by `SkikoMetalDeviceContractTest`.
   */
  const val SkikoMetalDeviceClass: String = "MetalDevice"

  const val SkikoMetalDeviceAdapter: String = "adapter"

  /** Finds only the Skia layer owned by [window], once that window is displayable. */
  fun findSkiaLayer(window: Window): Any? {
    if (!window.isDisplayable) return null
    return findSkiaLayerComponent(window) ?: findComposeWindowSkiaLayer(window)
  }

  /** Returns Skiko's native top-level window handle once [window] is displayable. */
  fun findNativeWindowHandle(window: Window): Long? = onEdt {
    val layer = findSkiaLayer(window) ?: return@onEdt null
    (layer.invokeNoArg("getWindowHandle") as? Long)?.takeIf { it != 0L }
  }

  /**
   * The renderer Compose draws [layer] with: `SkiaLayer` owns a frame driver, whose frame producer
   * holds the renderer for the window's graphics API.
   */
  fun requireRenderer(layer: Any, expectedClass: String): Any {
    val driver =
      layer.invokeNoArg(SkiaLayerFrameDriver)
        ?: throw MlnFfiHostException("$SkiaLayerClass.$SkiaLayerFrameDriver returned null")
    val producer =
      driver.getField("producer") ?: throw MlnFfiHostException("$FrameDriverClass.producer was null")
    val renderer =
      producer.getField("renderer")
        ?: throw MlnFfiHostException("$FrameProducerClass.renderer was null")
    if (!Class.forName(expectedClass).isAssignableFrom(renderer.javaClass)) {
      throw MlnFfiHostException(
        "Skiko renderer was ${renderer.javaClass.name}, expected $expectedClass. " +
          "Compose is probably rendering with a different backend than the map host assumed.",
      )
    }
    return renderer
  }

  /** The monitor Skiko holds while Metal or Direct3D draws and submits a frame. */
  fun requireRenderLock(layer: Any, rendererClass: String): Any =
    requireRenderer(layer, rendererClass).getField("drawLock")
      ?: throw MlnFfiHostException("$rendererClass.drawLock was null")

  /**
   * The Skia context a Metal or Direct3D [renderer] draws with. Skiko creates it on the first frame;
   * this creates it early, as that frame would, so the map need not wait for one.
   */
  fun findDirectContext(renderer: Any): DirectContext? =
    (renderer.getField("context") as? DirectContext)
      ?: run {
        renderer.invokeDeclaredNoArg("ensureContext")
        renderer.getField("context") as? DirectContext
      }

  /**
   * The Skia context of an OpenGL [renderer], or null until Compose's first frame creates it: making
   * it needs Compose's GL context current, which only the renderer's own frame does.
   */
  fun findOpenGlDirectContext(renderer: Any): DirectContext? =
    renderer.getField("glContext") as? DirectContext

  /**
   * The `ID3D12Device` Compose renders with on Windows, as Skiko hands it to Skia. Skiko creates
   * its own device wrapper with the swap chain on the first frame; null until then.
   */
  fun findDirect3DDevice(renderer: Any): Long? {
    val wrapper = renderer.getField("device") as? Long ?: return null
    if (wrapper == 0L) return null
    val method = renderer.javaClass.findMethod("getDirectXDevice", Long::class.javaPrimitiveType!!)
    method.isAccessible = true
    return (method.invoke(renderer, wrapper) as Long).takeIf { it != 0L }
  }

  /**
   * The Metal device Compose renders with on macOS; MapLibre must allocate its texture on the same
   * device Skia samples from. Skiko's `MetalDevice` value class is held boxed, as it is nullable,
   * but the inlined `long` is handled too.
   *
   * Null before Skiko has created it, which the caller reports as a context that does not exist yet
   * rather than as a failure.
   */
  fun findMetalDevice(renderer: Any): SkikoMetalDevice? {
    val device = renderer.getField("_device") ?: return null
    val ptr =
      when (device) {
        is Long -> device
        else ->
          device.getField("ptr") as? Long
            ?: device.invokeNoArg("getPtr") as? Long
            ?: throw MlnFfiHostException(
              "${device.javaClass.name} did not expose the Skiko MetalDevice pointer",
            )
      }
    if (ptr == 0L) return null
    return SkikoMetalDevice(ptr)
  }

  /** Runs [block] on the AWT event thread, where Skiko's internals are safe to touch. */
  fun <T> onEdt(block: () -> T): T {
    if (SwingUtilities.isEventDispatchThread()) return block()
    var result: Result<T>? = null
    SwingUtilities.invokeAndWait { result = runCatching(block) }
    return checkNotNull(result) { "EDT action did not execute" }.getOrThrow()
  }

  private fun findSkiaLayerComponent(window: Window): Any? =
    window.walkComponents().firstOrNull { isSkiaLayer(it) }

  private fun findComposeWindowSkiaLayer(window: Window): Any? {
    if (window.javaClass.name != ComposeWindowClass) return null
    return runCatching {
      val composePanel = window.getField("composePanel") ?: return@runCatching null
      val content =
        composePanel.invokeDeclaredNoArg("getContentComponent") ?: return@runCatching null
      if (isSkiaLayer(content)) content
      else (content as? Component)?.walkComponents()?.firstOrNull { isSkiaLayer(it) }
    }
      .getOrNull()
  }

  private fun isSkiaLayer(value: Any): Boolean = Class.forName(SkiaLayerClass).isInstance(value)

  private fun Component.walkComponents(): Sequence<Component> = sequence {
    yield(this@walkComponents)
    if (this@walkComponents is Container) {
      for (child in components) yieldAll(child.walkComponents())
    }
  }

  fun Any.invokeNoArg(name: String): Any? = javaClass.getMethod(name).invoke(this)

  fun Any.invokeDeclaredNoArg(name: String): Any? =
    javaClass.findMethod(name).let {
      it.isAccessible = true
      it.invoke(this)
    }

  fun Any.getField(name: String): Any? =
    javaClass.findField(name).let {
      it.isAccessible = true
      it.get(this)
    }

  fun Class<*>.staticInvoke(name: String, vararg args: Any?): Any? {
    val method =
      methods.firstOrNull { it.name == name && it.parameterCount == args.size }
        ?: throw NoSuchMethodException("$name/${args.size} on ${this.name}")
    return method.invoke(null, *args)
  }

  fun Class<*>.findField(name: String): Field {
    val cache = fieldCache.get(this)
    cache[name]?.let {
      return it
    }
    return cache.computeIfAbsent(name) { findUncachedField(it) }
  }

  private fun Class<*>.findUncachedField(name: String): Field {
    var current: Class<*>? = this
    while (current != null) {
      try {
        return current.getDeclaredField(name)
      } catch (_: NoSuchFieldException) {
        current = current.superclass
      }
    }
    throw NoSuchFieldException("${this.name}.$name")
  }

  fun Class<*>.findMethod(name: String, vararg parameterTypes: Class<*>): Method {
    var current: Class<*>? = this
    while (current != null) {
      try {
        return current.getDeclaredMethod(name, *parameterTypes)
      } catch (_: NoSuchMethodException) {
        current = current.superclass
      }
    }
    throw NoSuchMethodException("${this.name}.$name(${parameterTypes.joinToString { it.name }})")
  }
}

/**
 * Skiko's own Metal device wrapper (not the `id<MTLDevice>`, which is reached by sending
 * `adapter`), as a borrowed pointer. Skiko owns it; never retain or release it here.
 */
internal data class SkikoMetalDevice(val ptr: Long)
