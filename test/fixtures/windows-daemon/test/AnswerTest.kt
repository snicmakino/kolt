package smoke

import kotlin.test.Test
import kotlin.test.assertEquals

class AnswerTest {
  @Test
  fun returnsAnswer() {
    assertEquals(42, answer())
  }
}
