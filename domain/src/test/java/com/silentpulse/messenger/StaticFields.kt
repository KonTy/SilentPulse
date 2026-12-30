/*
 * Copyright (C) 2017 Moez Bhatti <moez.bhatti@gmail.com>
 *
 * This file is part of QKSMS.
 *
 * QKSMS is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QKSMS is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QKSMS.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.silentpulse.messenger

/**
 * Runs [block] with a static final field of an Android stub class set to [value], then restores it.
 *
 * The android.jar used by local unit tests leaves fields like Build.VERSION.SDK_INT and
 * Telephony.Sms.CONTENT_URI as 0 or null, and reflection can't write to final fields. Unsafe is
 * looked up by name because it isn't on the Android compile classpath.
 */
internal fun <T> withStaticField(owner: Class<*>, name: String, value: Any?, block: () -> T): T {
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    val fieldClass = java.lang.reflect.Field::class.java

    val field = owner.getField(name)
    val base = unsafeClass.getMethod("staticFieldBase", fieldClass).invoke(unsafe, field)
    val offset = unsafeClass.getMethod("staticFieldOffset", fieldClass).invoke(unsafe, field)

    val (setter, type) = when (field.type) {
        Int::class.javaPrimitiveType -> "putInt" to Int::class.javaPrimitiveType
        else -> "putObject" to Any::class.java
    }
    val put = unsafeClass.getMethod(setter, Any::class.java, Long::class.javaPrimitiveType, type)

    val original = field.get(null)
    put.invoke(unsafe, base, offset, value)
    try {
        return block()
    } finally {
        put.invoke(unsafe, base, offset, original)
    }
}

internal fun <T> withSdkInt(sdkInt: Int, block: () -> T): T =
        withStaticField(android.os.Build.VERSION::class.java, "SDK_INT", sdkInt, block)
