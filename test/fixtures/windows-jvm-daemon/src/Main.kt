package smoke

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable private data class Answer(val value: Int)

internal fun answerJson(): String = Json.encodeToString(Answer.serializer(), Answer(42))

fun main() = println(answerJson())
