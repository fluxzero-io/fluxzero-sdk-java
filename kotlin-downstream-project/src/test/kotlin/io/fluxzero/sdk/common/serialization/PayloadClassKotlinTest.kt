package io.fluxzero.sdk.common.serialization

import com.fasterxml.jackson.core.type.TypeReference
import io.fluxzero.common.serialization.JsonUtils
import io.fluxzero.sdk.common.Message
import io.fluxzero.sdk.web.WebResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.lang.reflect.Type

class PayloadClassKotlinTest {
    @Test
    fun `class argument infers nested expression and callable reference`() {
        val response = WebResponse.builder().payload("{\"value\":\"test\"}").build()
        assertEquals("test", JsonUtils.readTree(response.getPayloadAs(String::class.java)).path("value").asText())
        val text = response.getPayloadAs(String::class.java)
        assertEquals(true, text.startsWith("{"))
        val convert: (Class<String>) -> String = response::getPayloadAs
        assertEquals(text, convert(String::class.java))
        assertEquals(text, response.getPayloadAs<String>(String::class.java))
    }

    @Test
    fun `parameterized and erased class types retain Type API`() {
        val message = Message(listOf("first", "second"))
        val type = object : TypeReference<List<String>>() {}.type
        val result: List<String> = message.getPayloadAs(type)
        assertEquals(listOf("first", "second"), result)
        val unknown: Class<*> = String::class.java
        val text: String = Message("value").getPayloadAs(unknown as Type)
        assertEquals("value", text)
    }
}
