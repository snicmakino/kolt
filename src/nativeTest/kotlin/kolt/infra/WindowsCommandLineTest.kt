package kolt.infra

import kotlin.test.Test
import kotlin.test.assertEquals

class WindowsCommandLineTest {

  @Test
  fun simpleArgPassesThroughUnquoted() {
    assertEquals("foo", joinToWindowsCommandLine(listOf("foo")))
  }

  @Test
  fun whitespaceArgIsQuoted() {
    assertEquals("\"a b\"", joinToWindowsCommandLine(listOf("a b")))
  }

  @Test
  fun tabCharacterTriggersQuoting() {
    assertEquals("\"a\tb\"", joinToWindowsCommandLine(listOf("a\tb")))
  }

  @Test
  fun embeddedQuoteIsEscapedAndArgQuoted() {
    // say"hi -> "say\"hi"
    assertEquals("\"say\\\"hi\"", joinToWindowsCommandLine(listOf("say\"hi")))
  }

  @Test
  fun emptyArgBecomesEmptyQuotes() {
    assertEquals("\"\"", joinToWindowsCommandLine(listOf("")))
  }

  @Test
  fun loneBackslashesAreLiteralWhenNotBeforeQuote() {
    // a\b has no quoting trigger, backslashes stay literal and unquoted
    assertEquals("a\\b", joinToWindowsCommandLine(listOf("a\\b")))
  }

  @Test
  fun backslashRunBeforeQuoteIsDoubledPlusEscapedQuote() {
    // input: a\"b  (one backslash then a quote then b)
    // the run of 1 backslash before the quote becomes 2 backslashes,
    // plus the escaped quote \" -> a\\\"b, and the embedded quote forces wrapping.
    assertEquals("\"a\\\\\\\"b\"", joinToWindowsCommandLine(listOf("a\\\"b")))
  }

  @Test
  fun trailingBackslashesAreDoubledWhenArgQuoted() {
    // input: "a b\\"  -> arg quoted due to space; the 2 trailing backslashes
    // precede the closing quote and must be doubled to 4 so the quote is not escaped.
    assertEquals("\"a b\\\\\\\\\"", joinToWindowsCommandLine(listOf("a b\\\\")))
  }

  @Test
  fun trailingBackslashesStayLiteralWhenArgNotQuoted() {
    // input: ab\\ with no whitespace/quote trigger stays unquoted and literal.
    assertEquals("ab\\\\", joinToWindowsCommandLine(listOf("ab\\\\")))
  }

  @Test
  fun multipleArgsJoinedWithSingleSpaces() {
    assertEquals("foo \"a b\" baz", joinToWindowsCommandLine(listOf("foo", "a b", "baz")))
  }

  @Test
  fun emptyArgListYieldsEmptyString() {
    assertEquals("", joinToWindowsCommandLine(emptyList()))
  }
}
