package smoke

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AnswerTest {
  @Test
  fun encodesTheAnswer() {
    assertEquals("{\"value\":42}", answerJson())
  }
}
