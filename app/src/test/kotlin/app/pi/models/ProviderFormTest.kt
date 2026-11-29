package app.pi.models

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderFormTest {

    @Test
    fun compatAndPerModelOverridesRoundTripLossless() {
        val raw = Json.parseToJsonElement(
            """
            {
              "name": "My Gateway",
              "baseUrl": "https://gw.example.com/v1",
              "api": "openai-completions",
              "apiKey": "${'$'}GW_KEY",
              "authHeader": true,
              "compat": {
                "thinkingFormat": "deepseek",
                "maxTokensField": "max_completion_tokens",
                "supportsDeveloperRole": false,
                "supportsReasoningEffort": true,
                "supportsStore": false,
                "supportsUsageInStreaming": false,
                "openRouterRouting": { "allow_fallbacks": false }
              },
              "modelOverrides": {
                "claude-sonnet-4-5": { "contextWindow": 200000 },
                "claude-opus-4-5": { "maxTokens": 16384 }
              },
              "models": [
                {
                  "id": "r1",
                  "name": "DeepSeek R1",
                  "api": "openai-responses",
                  "baseUrl": "https://r1.example.com/v1",
                  "reasoning": true,
                  "input": ["text", "image"],
                  "contextWindow": 131072,
                  "maxTokens": 16384,
                  "compat": {
                    "thinkingFormat": "qwen",
                    "supportsStore": true,
                    "vllmPriority": 2
                  }
                }
              ]
            }
            """.trimIndent(),
        ).jsonObject

        val form = ProviderForm.from("my-gw", raw)
        assertEquals(2, form.modelOverridesCount)
        assertEquals("deepseek", form.compat.thinkingFormat)
        assertEquals("max_completion_tokens", form.compat.maxTokensField)
        assertEquals(false, form.compat.supportsDeveloperRole)
        assertEquals(true, form.compat.supportsReasoningEffort)
        assertEquals(false, form.compat.supportsStore)
        assertTrue(form.compat.extra.containsKey("supportsUsageInStreaming"))
        assertTrue(form.compat.extra.containsKey("openRouterRouting"))

        assertEquals(1, form.models.size)
        val m = form.models.first()
        assertEquals("openai-responses", m.api)
        assertEquals("https://r1.example.com/v1", m.baseUrl)
        assertEquals("qwen", m.compat.thinkingFormat)
        assertEquals(true, m.compat.supportsStore)
        assertNull(m.compat.supportsDeveloperRole)
        assertTrue(m.compat.extra.containsKey("vllmPriority"))

        // Mutate a compat toggle and serialize back
        val edited = form.copy(
            compat = form.compat.copy(supportsDeveloperRole = null, thinkingFormat = "qwen"),
            models = listOf(m.copy(compat = m.compat.copy(maxTokensField = "max_tokens"))),
        )
        val result = edited.toJson()
        assertTrue(result is ProviderForm.Result.Ok)
        val out = (result as ProviderForm.Result.Ok).json

        // Provider compat preserves unknown keys and applies UI edits
        val outCompat = out["compat"]!!.jsonObject
        assertEquals("qwen", outCompat["thinkingFormat"]!!.jsonPrimitive.content)
        assertNull(outCompat["supportsDeveloperRole"])
        assertEquals(true, outCompat["supportsReasoningEffort"]!!.jsonPrimitive.boolean)
        assertEquals(false, outCompat["supportsUsageInStreaming"]!!.jsonPrimitive.boolean)
        assertTrue(outCompat.containsKey("openRouterRouting"))

        // modelOverrides preserved lossless
        assertEquals(2, out["modelOverrides"]!!.jsonObject.size)

        // Per-model api/baseUrl/compat preserved
        val outModel = out["models"]!!.jsonArray.first().jsonObject
        assertEquals("openai-responses", outModel["api"]!!.jsonPrimitive.content)
        assertEquals("https://r1.example.com/v1", outModel["baseUrl"]!!.jsonPrimitive.content)
        val outModelCompat = outModel["compat"]!!.jsonObject
        assertEquals("qwen", outModelCompat["thinkingFormat"]!!.jsonPrimitive.content)
        assertEquals("max_tokens", outModelCompat["maxTokensField"]!!.jsonPrimitive.content)
        assertEquals("2", outModelCompat["vllmPriority"]!!.jsonPrimitive.content)
    }

    @Test
    fun emptyCompatIsOmittedFromSerializedJson() {
        val form = ProviderForm(
            id = "clean",
            baseUrl = "https://api.example.com/v1",
            api = "openai-completions",
            models = listOf(ProviderForm.ModelForm(id = "gpt-4o")),
        )
        val out = (form.toJson() as ProviderForm.Result.Ok).json
        assertNull(out["compat"])
        val m = out["models"]!!.jsonArray.first().jsonObject
        assertNull(m["compat"])
        assertNull(m["api"])
        assertNull(m["baseUrl"])
    }

    @Test
    fun hasEffectiveOverrideMatchesPiSdkRules() {
        val apiOnly = (ProviderForm(id = "deepseek", api = "openai-responses").toJson() as ProviderForm.Result.Ok).json
        assertTrue(!ProviderForm.hasEffectiveOverride(apiOnly))

        val nameOnly = (ProviderForm(id = "deepseek", name = "My DeepSeek").toJson() as ProviderForm.Result.Ok).json
        assertTrue(!ProviderForm.hasEffectiveOverride(nameOnly))

        val withBaseUrl = (ProviderForm(id = "deepseek", baseUrl = "https://proxy.example.com/v1").toJson() as ProviderForm.Result.Ok).json
        assertTrue(ProviderForm.hasEffectiveOverride(withBaseUrl))

        val withCompat = (ProviderForm(id = "deepseek", compat = ProviderForm.CompatForm(supportsStore = false)).toJson() as ProviderForm.Result.Ok).json
        assertTrue(ProviderForm.hasEffectiveOverride(withCompat))
    }

    @Test
    fun imageOutputCostRoundTripsAndErrorFormatterCleansDuplicatePrefix() {
        val form = ProviderForm(
            id = "img-gw",
            baseUrl = "https://api.example.com/v1",
            models = listOf(
                ProviderForm.ModelForm(
                    id = "img-model",
                    costInput = "1.5",
                    costOutput = "6",
                    costImageOutput = "30",
                ),
            ),
        )
        val out = (form.toJson() as ProviderForm.Result.Ok).json
        val parsed = ProviderForm.from("img-gw", out)
        assertEquals("30", parsed.models.first().costImageOutput)

        val formatted = ProviderForm.formatSdkProviderError(
            raw = "Provider \"deepseek\": Provider deepseek: must specify \"baseUrl\", \"headers\", \"compat\", \"modelOverrides\", or \"models\".",
            providerId = "deepseek",
            overriding = true,
            hasExistingOverride = false,
        )
        assertTrue(!formatted.contains("Provider deepseek:"))
        assertTrue(formatted.contains("deepseek"))
    }

    @Test
    fun mergeProbedModelsPreservesExistingDropsBlankPlaceholderAndDeduplicates() {
        val handTuned = ProviderForm.ModelForm(
            id = "deepseek-r1",
            name = "My Hand-Tuned R1",
            contextWindow = "65536",
            reasoning = true,
            costInput = "0.55",
            costOutput = "2.19",
            costOutput = "2.19",
        )
        val blankPlaceholder = ProviderForm.ModelForm()
        val incoming = listOf(
            ProviderForm.fromProbedModel(
                id = " deepseek-r1 ",
                name = "Upstream R1",
                contextWindow = 131072,
                reasoning = false,
            ),
            ProviderForm.fromProbedModel(
                id = "gpt-4o",
                name = "gpt-4o",
                contextWindow = 128000,
                maxTokens = 16384,
                reasoning = null,
                acceptsImages = true,
            ),
            ProviderForm.fromProbedModel(id = "gpt-4o", name = "Duplicate"),
            ProviderForm.fromProbedModel(id = "   "),
            ProviderForm.fromProbedModel(
                id = "claude-sonnet-4-5",
                name = "Claude Sonnet 4.5",
                reasoning = true,
            ),
        )
        val merged = ProviderForm.mergeProbedModels(listOf(handTuned, blankPlaceholder), incoming)
        assertEquals(3, merged.size)
        // Existing model untouched, blank placeholder cleaned
        assertEquals("My Hand-Tuned R1", merged[0].name)
        assertEquals("65536", merged[0].contextWindow)
        assertEquals("0.55", merged[0].costInput)
        // Newly added models have clean metadata and serialize to valid Pi models.json
        assertEquals("gpt-4o", merged[1].id)
        assertEquals("", merged[1].name) // stripped when identical to id
        assertEquals("128000", merged[1].contextWindow)
        assertEquals("16384", merged[1].maxTokens)
        assertEquals(true, merged[1].acceptsImages)
        assertEquals(false, merged[1].reasoning)
        assertEquals("claude-sonnet-4-5", merged[2].id)
        assertEquals("Claude Sonnet 4.5", merged[2].name)
        assertEquals(true, merged[2].reasoning)

        val serialized = ProviderForm(
            id = "gw",
            baseUrl = "https://gw.example.com/v1",
            api = "openai-completions",
            models = merged,
        ).toJson()
        assertTrue(serialized is ProviderForm.Result.Ok)
        val arr = (serialized as ProviderForm.Result.Ok).json["models"]!!.jsonArray
        assertEquals(3, arr.size)
        assertEquals("gpt-4o", arr[1].jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("128000", arr[1].jsonObject["contextWindow"]!!.jsonPrimitive.content)
    }
}
