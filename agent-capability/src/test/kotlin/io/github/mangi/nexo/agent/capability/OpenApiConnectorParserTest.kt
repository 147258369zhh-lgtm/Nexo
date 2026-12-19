package io.github.mangi.nexo.agent.capability

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenApiConnectorParserTest {
    private val spec = JSONObject()
        .put("openapi", "3.1.0")
        .put(
            "info",
            JSONObject()
                .put("title", "Project API")
                .put("description", "Manage projects"),
        )
        .put("servers", org.json.JSONArray().put(JSONObject().put("url", "https://api.example.com/v1")))
        .put(
            "paths",
            JSONObject()
                .put(
                    "/projects/{projectId}",
                    JSONObject()
                        .put(
                            "parameters",
                            org.json.JSONArray().put(
                                JSONObject()
                                    .put("name", "projectId")
                                    .put("in", "path")
                                    .put("required", true)
                                    .put("schema", JSONObject().put("type", "string")),
                            ),
                        )
                        .put(
                            "get",
                            JSONObject()
                                .put("operationId", "getProject")
                                .put("summary", "Read a project")
                                .put(
                                    "parameters",
                                    org.json.JSONArray().put(
                                        JSONObject()
                                            .put("name", "expand")
                                            .put("in", "query")
                                            .put("schema", JSONObject().put("type", "boolean")),
                                    ),
                                ),
                        )
                        .put(
                            "patch",
                            JSONObject()
                                .put("operationId", "updateProject")
                                .put(
                                    "requestBody",
                                    JSONObject()
                                        .put("required", true)
                                        .put(
                                            "content",
                                            JSONObject().put(
                                                "application/json",
                                                JSONObject().put(
                                                    "schema",
                                                    JSONObject()
                                                        .put("type", "object")
                                                        .put(
                                                            "properties",
                                                            JSONObject().put(
                                                                "name",
                                                                JSONObject().put("type", "string"),
                                                            ),
                                                        )
                                                        .put("required", org.json.JSONArray().put("name")),
                                                ),
                                            ),
                                        ),
                                ),
                        ),
                ),
        )

    @Test
    fun importsSafeOperationsAndKeepsThemDisabledUntilExplicitApproval() {
        val result = OpenApiConnectorParser.parse(
            specification = spec.toString(),
            sourceUrl = "https://api.example.com/openapi.json",
            requestedName = "",
            connectorId = "api-test",
            authType = ApiConnectorAuthType.BEARER,
            authHeaderName = "X-API-Key",
        )

        assertEquals("Project API", result.connector.name)
        assertEquals("https://api.example.com/v1", result.connector.baseUrl)
        assertEquals(2, result.connector.actions.size)
        assertTrue(result.connector.actions.all { !it.enabled })
        val get = result.connector.actions.single { it.name == "get_project" }
        assertEquals(ApiHttpMethod.GET, get.method)
        assertEquals(listOf("projectId"), get.pathParameters)
        assertEquals(listOf("expand"), get.queryParameters)
        assertFalse(get.destructive)
        val patch = result.connector.actions.single { it.name == "update_project" }
        assertEquals(listOf("name"), patch.bodyParameters)
        assertTrue(patch.destructive)
        val schema = JSONObject(patch.inputSchemaJson)
        assertEquals("string", schema.getJSONObject("properties").getJSONObject("name").getString("type"))
        val required = schema.getJSONArray("required")
        assertTrue((0 until required.length()).any { required.getString(it) == "name" })
    }

    @Test
    fun rejectsUnresolvedServerVariablesAndUnsafeBodies() {
        val invalidServer = JSONObject(spec.toString()).put(
            "servers",
            org.json.JSONArray().put(JSONObject().put("url", "https://{tenant}.example.com/api")),
        )
        assertThrows(ApiConnectorException::class.java) {
            OpenApiConnectorParser.parse(
                specification = invalidServer.toString(),
                sourceUrl = "https://api.example.com/openapi.json",
                requestedName = "",
                connectorId = "api-test",
                authType = ApiConnectorAuthType.NONE,
                authHeaderName = "X-API-Key",
            )
        }

        val multipartOnly = JSONObject(spec.toString())
        val path = multipartOnly.getJSONObject("paths").getJSONObject("/projects/{projectId}")
        path.getJSONObject("patch").getJSONObject("requestBody")
            .put("content", JSONObject().put("multipart/form-data", JSONObject().put("schema", JSONObject())))
        val result = OpenApiConnectorParser.parse(
            specification = multipartOnly.toString(),
            sourceUrl = "https://api.example.com/openapi.json",
            requestedName = "",
            connectorId = "api-test",
            authType = ApiConnectorAuthType.NONE,
            authHeaderName = "X-API-Key",
        )
        assertEquals(1, result.connector.actions.size)
        assertEquals(1, result.skippedOperations)
    }

    @Test
    fun rejectsNonOpenApiDocuments() {
        assertThrows(ApiConnectorException::class.java) {
            OpenApiConnectorParser.parse(
                specification = "{\"swagger\":\"2.0\"}",
                sourceUrl = "https://api.example.com/openapi.json",
                requestedName = "",
                connectorId = "api-test",
                authType = ApiConnectorAuthType.NONE,
                authHeaderName = "X-API-Key",
            )
        }
    }

    @Test
    fun resolvesNestedRefsAllOfOneOfCycleGuardAndFormUrlEncoded() {
        val nestedSpec = """
            {
              "openapi": "3.0.3",
              "info": { "title": "Nested API" },
              "servers": [{ "url": "https://nested.example.com" }],
              "components": {
                "schemas": {
                  "Tag": { "type": "object", "properties": { "label": { "type": "string" } } },
                  "Node": {
                    "type": "object",
                    "properties": {
                      "name": { "type": "string" },
                      "tags": { "type": "array", "items": { "${'$'}ref": "#/components/schemas/Tag" } },
                      "self": { "${'$'}ref": "#/components/schemas/Node" }
                    },
                    "required": ["name"]
                  },
                  "CreateInput": {
                    "allOf": [
                      { "${'$'}ref": "#/components/schemas/Node" },
                      {
                        "type": "object",
                        "properties": {
                          "mode": { "oneOf": [{ "type": "string" }, { "type": "integer" }] }
                        }
                      }
                    ]
                  }
                }
              },
              "paths": {
                "/nodes": {
                  "post": {
                    "operationId": "createNode",
                    "requestBody": {
                      "required": true,
                      "content": {
                        "application/json": { "schema": { "${'$'}ref": "#/components/schemas/CreateInput" } }
                      }
                    }
                  }
                },
                "/oauth/form": {
                  "post": {
                    "operationId": "submitForm",
                    "requestBody": {
                      "required": true,
                      "content": {
                        "application/x-www-form-urlencoded": {
                          "schema": {
                            "type": "object",
                            "properties": { "code": { "type": "string" } },
                            "required": ["code"]
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
        """.trimIndent()
        val result = OpenApiConnectorParser.parse(
            specification = nestedSpec,
            sourceUrl = "",
            requestedName = "",
            connectorId = "api-nested",
            authType = ApiConnectorAuthType.NONE,
            authHeaderName = "X-API-Key",
        )
        assertEquals(2, result.connector.actions.size)
        val create = result.connector.actions.single { it.name == "create_node" }
        val props = JSONObject(create.inputSchemaJson).getJSONObject("properties")
        assertEquals("string", props.getJSONObject("tags").getJSONObject("items").getJSONObject("properties").getJSONObject("label").getString("type"))
        assertEquals("object", props.getJSONObject("self").getString("type"))
        assertEquals(2, props.getJSONObject("mode").getJSONArray("oneOf").length())

        val form = result.connector.actions.single { it.name == "submit_form" }
        assertEquals("application/x-www-form-urlencoded", form.contentType)
        assertEquals(listOf("code"), form.bodyParameters)
    }

    @Test
    fun parsesBasicYamlAndCreatesManualSingleEndpoint() {
        val yaml = """
            openapi: 3.0.1
            info:
              title: YAML Demo
            servers:
              - url: https://yaml.example.com/v1
            paths:
              /items:
                get:
                  operationId: listItems
                  summary: List items
        """.trimIndent()
        val yamlResult = OpenApiConnectorParser.parse(
            specification = yaml,
            sourceUrl = "",
            requestedName = "",
            connectorId = "api-yaml",
            authType = ApiConnectorAuthType.NONE,
            authHeaderName = "X-API-Key",
        )
        assertEquals("YAML Demo", yamlResult.connector.name)
        assertEquals("https://yaml.example.com/v1", yamlResult.connector.baseUrl)
        assertEquals("list_items", yamlResult.connector.actions.single().name)

        val manual = OpenApiConnectorParser.createManualSingleEndpoint(
            connectorId = "api-manual",
            name = "Manual Endpoint",
            baseUrl = "https://manual.example.com",
            method = ApiHttpMethod.POST,
            path = "/items/{itemId}",
            queryParameters = listOf("dryRun"),
            bodyParameters = listOf("title"),
            contentType = "application/x-www-form-urlencoded",
            authType = ApiConnectorAuthType.WEB_SESSION,
            vaultEntryId = "vault-1",
        )
        assertEquals("Manual Endpoint", manual.name)
        assertEquals(ApiConnectorAuthType.WEB_SESSION, manual.authType)
        assertEquals("vault-1", manual.vaultEntryId)
        val action = manual.actions.single()
        assertEquals(listOf("itemId"), action.pathParameters)
        assertEquals(listOf("dryRun"), action.queryParameters)
        assertEquals(listOf("title"), action.bodyParameters)
        assertEquals("application/x-www-form-urlencoded", action.contentType)
    }
}
