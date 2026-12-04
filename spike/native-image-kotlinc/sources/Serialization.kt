import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable data class Message(val value: String, val count: Int)

fun main() {
  val original = Message("native image", 7)
  val encoded = Json.encodeToString(Message.serializer(), original)
  check(Json.decodeFromString(Message.serializer(), encoded) == original)
  println(encoded)
}
