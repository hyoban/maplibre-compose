package org.maplibre.compose.desktop.skiko

import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pins the Compose Desktop and Skiko internals the default host reflects into, so that a Compose
 * upgrade that moves one fails here rather than as a blank map at runtime. Only existence is
 * asserted, so this runs headlessly on any platform whichever backend that platform uses.
 *
 * A failure means Compose or Skiko moved something and `SkikoReflection` needs updating to match.
 */
class SkikoReflectionContractTest {

  @Test
  fun `field reads observe a replaced value`() {
    val target = InheritedTarget()
    with(SkikoReflection) {
      assertEquals("initial", target.getField("context"))
      target.replaceContext("replacement")
      assertEquals("replacement", target.getField("context"))
    }
  }

  @Test
  fun `static invocation accepts the null result of a void method`() {
    StaticTarget.called = false
    assertNull(with(SkikoReflection) { StaticTarget::class.java.staticInvoke("record") })
    assertTrue(StaticTarget.called)
  }

  @Test
  fun `SkiaLayer exposes its frame driver and backing layer`() {
    val skiaLayer = Class.forName(SkikoReflection.SkiaLayerClass)
    assertMethod(skiaLayer, SkikoReflection.SkiaLayerFrameDriver)
    assertMethod(skiaLayer, "getWindowHandle")
    assertField(skiaLayer, "backedLayer")
  }

  @Test
  fun `ComposeWindow exposes the panel the host walks to find the layer`() {
    assertField(Class.forName(SkikoReflection.ComposeWindowClass), "composePanel")
  }

  @Test
  fun `the frame driver leads to the renderer`() {
    assertField(Class.forName(SkikoReflection.FrameDriverClass), "producer")
    assertField(Class.forName(SkikoReflection.FrameProducerClass), "renderer")
  }

  @Test
  fun `Metal and Direct3D renderers expose their lock and Skia context`() {
    for (renderer in listOf(SkikoReflection.MetalRendererClass, SkikoReflection.Direct3dRendererClass)) {
      val type = Class.forName(renderer)
      assertField(type, "drawLock")
      assertField(type, "context")
      assertMethod(type, "ensureContext")
    }
  }

  @Test
  fun `the Metal renderer exposes its device`() {
    assertField(Class.forName(SkikoReflection.MetalRendererClass), "_device")
  }

  @Test
  fun `the Direct3D renderer exposes its device and the ID3D12Device inside it`() {
    val type = Class.forName(SkikoReflection.Direct3dRendererClass)
    assertField(type, "device")
    val found =
      runCatching {
          with(SkikoReflection) {
            type.findMethod("getDirectXDevice", Long::class.javaPrimitiveType!!)
          }
        }
        .getOrNull()
    assertNotNull(found, "${type.name} no longer declares getDirectXDevice(long)")
  }

  @Test
  fun `the Linux OpenGL renderer exposes its native and Skia contexts`() {
    assertField(Class.forName(SkikoReflection.LinuxOpenGlRendererClass), "context")
    assertField(Class.forName(SkikoReflection.OpenGlRendererClass), "glContext")
  }

  @Test
  fun `the Linux drawing surface helpers are callable`() {
    val helpers = Class.forName(SkikoReflection.AwtLinuxDrawingSurfaceHelpersClass)
    assertStaticMethod(helpers, "lockLinuxDrawingSurface", parameterCount = 1)
    assertStaticMethod(helpers, "unlockLinuxDrawingSurface", parameterCount = 1)

    // Skiko generates this synthetic accessor for an internal member; it is the only way to make
    // the window's GL context current from outside Skiko.
    assertStaticMethod(
      Class.forName(SkikoReflection.LinuxOpenGlRendererHelpersClass),
      "access\$makeCurrent",
      parameterCount = 2,
    )
  }

  private fun assertField(owner: Class<*>, name: String) {
    val found = runCatching { with(SkikoReflection) { owner.findField(name) } }.getOrNull()
    assertNotNull(found, "${owner.name} no longer declares the field '$name'")
  }

  private fun assertMethod(owner: Class<*>, name: String) {
    val found = runCatching { with(SkikoReflection) { owner.findMethod(name) } }.getOrNull()
    assertNotNull(found, "${owner.name} no longer declares the method '$name'")
  }

  private fun assertStaticMethod(owner: Class<*>, name: String, parameterCount: Int) {
    val found =
      owner.methods.firstOrNull {
        it.name == name && it.parameterCount == parameterCount && Modifier.isStatic(it.modifiers)
      }
    assertNotNull(
      found,
      "${owner.name} no longer declares a static '$name' taking $parameterCount argument(s)",
    )
  }

  class StaticTarget {
    companion object {
      var called = false

      @JvmStatic
      fun record() {
        called = true
      }
    }
  }

  open class FieldTarget {
    private var context = "initial"

    fun replaceContext(value: String) {
      context = value
    }
  }

  class InheritedTarget : FieldTarget()
}
