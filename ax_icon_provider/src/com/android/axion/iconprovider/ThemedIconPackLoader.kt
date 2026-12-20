package com.android.axion.iconprovider

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Resources
import android.util.ArrayMap
import android.util.Log
import com.android.axion.iconloader.ThemedIconItem
import com.android.axion.iconprovider.customicon.IconPackDrawableResolver
import com.android.axion.iconprovider.customicon.IconPackPreferenceStore
import org.xmlpull.v1.XmlPullParser

object ThemedIconPackLoader {
    private const val TAG = "ThemedIconPackLoader"
    private const val TAG_ICON = "icon"
    private const val ATTR_PACKAGE = "package"
    private const val ATTR_DRAWABLE = "drawable"

    private val componentDrawableMap = ArrayMap<android.content.ComponentName, String>()
    private val componentItemCache = ArrayMap<android.content.ComponentName, ThemedIconItem>()
    private val drawableNameMap = ArrayMap<String, String>()
    private val themedItemCache = ArrayMap<String, ThemedIconItem>()
    private var packRes: Resources? = null
    private var loadedThemedIconPack: String? = null

    @Synchronized
    @JvmStatic
    fun getExternalThemedIconItem(
        context: Context,
        componentName: android.content.ComponentName,
    ): ThemedIconItem? {
        ensureLoadedLocked(context)
        componentItemCache[componentName]?.let { return it }
        val res = packRes ?: return null
        val pack = loadedThemedIconPack.takeUnless { it.isNullOrEmpty() } ?: return null
        val compDrawable = componentDrawableMap[componentName]
        if (compDrawable != null) {
            val resId = resolveDrawableId(res, pack, compDrawable)
            if (resId != 0) {
                val item = ThemedIconItem(res, resId)
                componentItemCache[componentName] = item
                return item
            }
        }
        return getExternalThemedIconItemLocked(componentName.packageName)
    }

    @Synchronized
    @JvmStatic
    fun getExternalThemedIconItem(context: Context, packageName: String): ThemedIconItem? {
        ensureLoadedLocked(context)
        return getExternalThemedIconItemLocked(packageName)
    }

    private fun ensureLoadedLocked(context: Context) {
        val currentPack = IconPackPreferenceStore.getThemedIconPackPackage(context)
        val packChanged = currentPack != loadedThemedIconPack
        if (packChanged || (packRes == null && currentPack.isNotEmpty())) {
            componentDrawableMap.clear()
            componentItemCache.clear()
            drawableNameMap.clear()
            themedItemCache.clear()
            loadedThemedIconPack = currentPack
            packRes = loadExternalThemedIconPack(
                context,
                componentDrawableMap,
                drawableNameMap,
                themedItemCache,
                currentPack,
            )
        }
    }

    private fun getExternalThemedIconItemLocked(packageName: String): ThemedIconItem? {
        themedItemCache[packageName]?.let { return it }
        val res = packRes ?: return null
        val pack = loadedThemedIconPack.takeUnless { it.isNullOrEmpty() } ?: return null
        val drawableName = drawableNameMap[packageName] ?: return null
        val resId = resolveDrawableId(res, pack, drawableName)
        if (resId == 0) {
            return null
        }
        val item = ThemedIconItem(res, resId)
        themedItemCache[packageName] = item
        return item
    }

    @Synchronized
    @JvmStatic
    fun clearCache() {
        IconPackPreferenceStore.clearCache()
        componentDrawableMap.clear()
        componentItemCache.clear()
        drawableNameMap.clear()
        themedItemCache.clear()
        packRes = null
        loadedThemedIconPack = null
    }

    private fun resolveDrawableId(res: Resources, packPackage: String, name: String): Int {
        val id = IconPackDrawableResolver.getDrawableId(res, packPackage, "${name}_foreground")
        if (id != 0) {
            return id
        }
        return IconPackDrawableResolver.getDrawableId(res, packPackage, name)
    }

    private fun loadExternalThemedIconPack(
        context: Context,
        compMap: ArrayMap<android.content.ComponentName, String>,
        nameMap: ArrayMap<String, String>,
        itemMap: ArrayMap<String, ThemedIconItem>,
        packPackage: String?,
    ): Resources? {
        if (packPackage.isNullOrEmpty()) {
            return null
        }
        val res = try {
            context.packageManager.getResourcesForApplication(packPackage)
        } catch (_: PackageManager.NameNotFoundException) {
            Log.w(TAG, "Themed icon pack not found: $packPackage")
            return null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load themed icon pack: $packPackage", e)
            return null
        }
        var loadedAny = false
        val mapResId = res.getIdentifier("grayscale_icon_map", "xml", packPackage)
        if (mapResId != 0) {
            loadThemedIconMapFromResource(itemMap, res, packPackage, mapResId)
            loadedAny = true
        }
        val filterResId = res.getIdentifier("appfilter", "xml", packPackage)
        if (filterResId != 0) {
            loadThemedIconMapFromAppFilter(compMap, nameMap, res, filterResId)
            loadedAny = true
        }
        return if (loadedAny) res else null
    }

    private fun loadThemedIconMapFromResource(
        map: ArrayMap<String, ThemedIconItem>,
        packRes: Resources,
        packPackage: String,
        resId: Int,
    ) {
        try {
            packRes.getXml(resId).use { parser ->
                val depth = parser.depth
                var type: Int
                while (parser.next().also { type = it } != XmlPullParser.START_TAG &&
                    type != XmlPullParser.END_DOCUMENT) {
                }
                while ((parser.next().also { type = it } != XmlPullParser.END_TAG ||
                    parser.depth > depth) && type != XmlPullParser.END_DOCUMENT) {
                    if (type != XmlPullParser.START_TAG) {
                        continue
                    }
                    if (TAG_ICON == parser.name) {
                        val pkg = parser.getAttributeValue(null, ATTR_PACKAGE)
                        if (pkg.isNullOrEmpty()) continue
                        var iconId = parser.getAttributeResourceValue(null, ATTR_DRAWABLE, 0)
                        if (iconId == 0) {
                            val rawName = parser.getAttributeValue(null, ATTR_DRAWABLE)
                                ?.removePrefix("@drawable/")
                                ?.removePrefix("@mipmap/")
                            if (!rawName.isNullOrEmpty()) {
                                iconId = resolveDrawableId(packRes, packPackage, rawName)
                            }
                        }
                        if (iconId != 0) {
                            map[pkg] = ThemedIconItem(packRes, iconId)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse themed icon map", e)
        }
    }

    private fun loadThemedIconMapFromAppFilter(
        compMap: ArrayMap<android.content.ComponentName, String>,
        map: ArrayMap<String, String>,
        packRes: Resources,
        resId: Int,
    ) {
        try {
            packRes.getXml(resId).use { parser ->
                var type: Int
                while (parser.next().also { type = it } != XmlPullParser.END_DOCUMENT) {
                    if (type != XmlPullParser.START_TAG || parser.name != "item") {
                        continue
                    }
                    val component = parser.getAttributeValue(null, "component")
                    val drawableName = parser.getAttributeValue(null, ATTR_DRAWABLE)
                    if (component.isNullOrEmpty() || drawableName.isNullOrEmpty()) {
                        continue
                    }
                    val cn = parseComponent(component)
                    if (cn != null && !compMap.containsKey(cn)) {
                        compMap[cn] = drawableName
                    }
                    val pkg = cn?.packageName ?: extractPackageFromComponent(component)
                    if (!pkg.isNullOrEmpty() && !map.containsKey(pkg)) {
                        map[pkg] = drawableName
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse themed appfilter", e)
        }
    }

    private fun parseComponent(raw: String): android.content.ComponentName? {
        if (!raw.startsWith("ComponentInfo{") || !raw.endsWith("}")) return null
        val inner = raw.substring(14, raw.length - 1)
        val slash = inner.indexOf('/')
        if (slash <= 0 || slash >= inner.length - 1) return null
        val pkg = inner.substring(0, slash)
        val clsPart = inner.substring(slash + 1)
        val cls = if (clsPart.startsWith(".")) "$pkg$clsPart" else clsPart
        return android.content.ComponentName(pkg, cls)
    }

    private fun extractPackageFromComponent(component: String): String? {
        if (component.startsWith("ComponentInfo{") && component.endsWith("}")) {
            val inner = component.substring(14, component.length - 1)
            val slash = inner.indexOf('/')
            return if (slash > 0) inner.substring(0, slash) else null
        }
        return null
    }
}
