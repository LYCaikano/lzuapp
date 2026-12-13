package li.lyc.lzuapp.util

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** 取出顶层标量字符串字段；缺失或非标量返回空串。 */
fun JsonObject.str(key: String): String = strOrNull(key).orEmpty()

/** 取出顶层标量字符串字段；缺失或非标量返回 null。 */
fun JsonObject.strOrNull(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

/** 取出顶层整型字段；缺失或不可解析返回 0。 */
fun JsonObject.intOrZero(key: String): Int = intOrNull(key) ?: 0

/** 取出顶层整型字段；缺失或不可解析返回 null。 */
fun JsonObject.intOrNull(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
