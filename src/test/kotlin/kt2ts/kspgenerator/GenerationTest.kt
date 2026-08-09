package kt2ts.kspgenerator

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.kspArgs
import com.tschuchort.compiletesting.symbolProcessorProviders
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

// [doc] runs the processor over real Kotlin sources and asserts the .ts it writes. Everything that
// depends on KSP resolution — value classes, @JsonTypeInfo, nullability, cross-file references —
// only exists here; ParserWriterTest covers the emission itself.
@OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class)
internal class GenerationTest {

    // [doc] the annotation is matched by short name in ClassWriter, on purpose: declaring it here
    // keeps Jackson out of this project's dependencies, test ones included.
    private val jsonTypeInfo =
        SourceFile.kotlin(
            "JsonTypeInfo.kt",
            """
            package com.fasterxml.jackson.annotation
            annotation class JsonTypeInfo(val use: String = "", val property: String = "")
            """,
        )

    private fun generate(
        tmp: Path,
        vararg sources: SourceFile,
        config: String,
    ): Map<String, String> {
        tmp.resolve("src").createDirectories()
        val configFile = tmp.resolve("kt2ts.json")
        configFile.writeText(config)
        val compilation =
            KotlinCompilation().apply {
                this.sources = sources.toList() + jsonTypeInfo
                symbolProcessorProviders = listOf(Kt2TsSymbolProcessorProvider())
                kspArgs = mutableMapOf("kt2ts:config" to configFile.toString())
                inheritClassPath = true
                messageOutputStream = System.out
            }
        val result = compilation.compile()
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode, result.messages)
        val generated = tmp.resolve("src/generated")
        if (!generated.toFile().exists()) return emptyMap()
        return generated
            .toFile()
            .walkTopDown()
            .filter { it.isFile }
            .associate {
                it.toPath().let { p -> generated.relativize(p).toString() to p.readText() }
            }
    }

    private fun config(vararg extra: String) =
        """
        {
          "clientDirectory": ".",
          "dropPackagePrefix": "test",
          "absoluteImport": true,
          "absoluteImportPrefix": "@/",
          "mapClass": "Record",
          ${extra.joinToString(",\n          ")}
        }
        """

    private val mappingsWithParser =
        """
        "mappings": {
          "java.time.Instant": {"tsFile": "domain/datetime.ts", "parser": "parseInstant"},
          "java.util.UUID": "domain/uuid.ts"
        }
        """
            .trim()

    // -------------------- non-regression --------------------

    @Test
    fun `without generateParsers the output is exactly what it was`(@TempDir tmp: Path) {
        val source =
            SourceFile.kotlin(
                "User.kt",
                """
                package test.domain
                import java.time.Instant
                import kt2ts.annotation.GenerateTypescript

                @GenerateTypescript
                data class UserInfos(val mail: String, val signupDate: Instant)
                """,
            )
        val generated = generate(tmp, source, config = config(mappingsWithParser))
        assertEquals(
            """
            import { Instant } from '@/domain/datetime';

            export interface UserInfos {
              mail: string;
              signupDate: Instant;
            }

            """
                .trimIndent() + "\n",
            generated["domain/User.generated.ts"],
        )
    }

    @Test
    fun `without generateParsers a whole file is untouched, parsers or not`(@TempDir tmp: Path) {
        // several projects already consume this generator: with the flag off, not one byte of the
        // output may move — enums, sealed hierarchies and value classes included
        val source =
            SourceFile.kotlin(
                "Everything.kt",
                """
                package test.domain
                import java.time.Instant
                import java.util.UUID
                import kt2ts.annotation.GenerateTypescript

                @JvmInline value class UserId(val value: UUID)

                enum class Role { User, Admin }

                @GenerateTypescript
                sealed class Event

                data class Signup(val id: UserId, val at: Instant, val role: Role) : Event()

                object Ping : Event()
                """,
            )
        val generated = generate(tmp, source, config = config(mappingsWithParser))
        assertEquals(
            """
            import { Instant } from '@/domain/datetime';
            import { NominalString } from '@/utils/nominal-class';

            export type UserId = NominalString<'UserId'>;

            export type Role =${" "}
             | 'User'
             | 'Admin'

            export type Event =
              | Ping
              | Signup

            export interface Signup {
              objectType: 'Signup';
              id: UserId;
              at: Instant;
              role: Role;
            }

            export interface Ping {
              objectType: 'Ping';
            }

            """
                .trimIndent() + "\n",
            generated["domain/Everything.generated.ts"],
        )
    }

    // -------------------- interfaces --------------------

    @Test
    fun `a mapped field with a parser is revived, one without is left alone`(@TempDir tmp: Path) {
        val source =
            SourceFile.kotlin(
                "User.kt",
                """
                package test.domain
                import java.time.Instant
                import java.util.UUID
                import kt2ts.annotation.GenerateTypescript

                @GenerateTypescript
                data class UserInfos(
                    val id: UUID,
                    val mail: String,
                    val signupDate: Instant,
                )
                """,
            )
        val generated =
            generate(tmp, source, config = config("\"generateParsers\": true", mappingsWithParser))
        assertEquals(
            """
            import { Instant, parseInstant } from '@/domain/datetime';
            import { UUID } from '@/domain/uuid';

            export interface UserInfos {
              id: UUID;
              mail: string;
              signupDate: Instant;
            }

            export function parseUserInfos(json: any): UserInfos {
              return {
                ...json,
                signupDate: parseInstant(json.signupDate),
              };
            }

            """
                .trimIndent() + "\n",
            generated["domain/User.generated.ts"],
        )
    }

    @Test
    fun `a type with nothing to convert still gets a parser`(@TempDir tmp: Path) {
        val source =
            SourceFile.kotlin(
                "Plain.kt",
                """
                package test.domain
                import kt2ts.annotation.GenerateTypescript

                @GenerateTypescript
                data class Plain(val mail: String, val count: Int, val active: Boolean)
                """,
            )
        val generated =
            generate(tmp, source, config = config("\"generateParsers\": true", mappingsWithParser))
        assertTrue(
            generated["domain/Plain.generated.ts"]!!.contains(
                """
                export function parsePlain(json: any): Plain {
                  return { ...json };
                }
                """
                    .trimIndent()
            ),
            generated["domain/Plain.generated.ts"],
        )
    }

    @Test
    fun `nullable, list, set, map and pair fields`(@TempDir tmp: Path) {
        val source =
            SourceFile.kotlin(
                "Shapes.kt",
                """
                package test.domain
                import java.time.Instant
                import kt2ts.annotation.GenerateTypescript

                @GenerateTypescript
                data class Shapes(
                    val optional: Instant?,
                    val dates: List<Instant>,
                    val uniqueDates: Set<Instant>,
                    val optionalDates: List<Instant?>,
                    val byKey: Map<String, Instant>,
                    val byKeyLists: Map<String, List<Instant>>,
                    val range: Pair<Instant, String>,
                    val untouched: List<String>,
                )
                """,
            )
        val generated =
            generate(tmp, source, config = config("\"generateParsers\": true", mappingsWithParser))
        assertEquals(
            """
            export function parseShapes(json: any): Shapes {
              return {
                ...json,
                optional: json.optional == null ? undefined : parseInstant(json.optional),
                dates: json.dates.map((e: any) => parseInstant(e)),
                uniqueDates: json.uniqueDates.map((e: any) => parseInstant(e)),
                optionalDates: json.optionalDates.map((e: any) => (e == null ? null : parseInstant(e))),
                byKey: Object.fromEntries(Object.entries(json.byKey).map(([k, v]: [string, any]) => [k, parseInstant(v)])),
                byKeyLists: Object.fromEntries(Object.entries(json.byKeyLists).map(([k, v]: [string, any]) => [k, v.map((e2: any) => parseInstant(e2))])),
                range: [parseInstant(json.range[0]), json.range[1]],
              };
            }
            """
                .trimIndent(),
            generated["domain/Shapes.generated.ts"]!!
                .let { it.substring(it.indexOf("export function")) }
                .trim(),
            generated["domain/Shapes.generated.ts"],
        )
    }

    // -------------------- sealed hierarchies --------------------

    @Test
    fun `a sealed hierarchy dispatches on the configured discriminator`(@TempDir tmp: Path) {
        val source =
            SourceFile.kotlin(
                "Responses.kt",
                """
                package test.domain
                import java.time.Instant
                import kt2ts.annotation.GenerateTypescript

                @GenerateTypescript
                sealed class Response

                data class Created(val at: Instant) : Response()

                object Empty : Response()
                """,
            )
        val generated =
            generate(tmp, source, config = config("\"generateParsers\": true", mappingsWithParser))
        val ts = generated["domain/Responses.generated.ts"]!!
        assertTrue(
            ts.contains(
                """
                export function parseResponse(json: any): Response {
                  switch (json.objectType) {
                    case 'Created':
                      return parseCreated(json);
                    case 'Empty':
                      return parseEmpty(json);
                    default:
                      throw new Error('Unknown Response objectType: ' + json.objectType);
                  }
                }
                """
                    .trimIndent()
            ),
            ts,
        )
        // the dispatch is written where the union is, above the functions it calls: only hoisted
        // declarations make that work
        assertTrue(ts.indexOf("parseResponse") < ts.indexOf("export function parseCreated"), ts)
        assertTrue(
            ts.contains(
                """
                export function parseEmpty(json: any): Empty {
                  return { ...json };
                }
                """
                    .trimIndent()
            ),
            ts,
        )
    }

    @Test
    fun `a JsonTypeInfo property on the parent wins over the configured default`(
        @TempDir tmp: Path
    ) {
        val source =
            SourceFile.kotlin(
                "Commands.kt",
                """
                package test.domain
                import com.fasterxml.jackson.annotation.JsonTypeInfo
                import kt2ts.annotation.GenerateTypescript

                @GenerateTypescript
                @JsonTypeInfo(property = "_type")
                sealed class Command

                data class Rename(val name: String) : Command()
                """,
            )
        val generated =
            generate(tmp, source, config = config("\"generateParsers\": true", mappingsWithParser))
        val ts = generated["domain/Commands.generated.ts"]!!
        assertTrue(ts.contains("switch (json._type) {"), ts)
        assertTrue(ts.contains("throw new Error('Unknown Command _type: ' + json._type);"), ts)
        // and the subtype still declares the same discriminator
        assertTrue(ts.contains("_type: 'Rename';"), ts)
    }

    // -------------------- value classes --------------------

    @Test
    fun `a value class over a mapped type is revived as that type`(@TempDir tmp: Path) {
        val source =
            SourceFile.kotlin(
                "Event.kt",
                """
                package test.domain
                import java.time.Instant
                import kt2ts.annotation.GenerateTypescript

                @JvmInline value class EventDate(val value: Instant)

                @GenerateTypescript
                data class Event(val date: EventDate, val dates: List<EventDate>)
                """,
            )
        val generated =
            generate(tmp, source, config = config("\"generateParsers\": true", mappingsWithParser))
        val ts = generated["domain/Event.generated.ts"]!!
        // Jackson erases the value class: the field carries an Instant, and so does its parser
        assertTrue(ts.contains("export type EventDate = Instant;"), ts)
        assertTrue(
            ts.contains(
                """
                export function parseEventDate(json: any): EventDate {
                  return parseInstant(json);
                }
                """
                    .trimIndent()
            ),
            ts,
        )
        assertTrue(ts.contains("date: parseInstant(json.date),"), ts)
        assertTrue(ts.contains("dates: json.dates.map((e: any) => parseInstant(e)),"), ts)
    }

    @Test
    fun `a value class over a scalar gets no parser, it is a string on the wire`(
        @TempDir tmp: Path
    ) {
        val source =
            SourceFile.kotlin(
                "Ids.kt",
                """
                package test.domain
                import java.util.UUID
                import kt2ts.annotation.GenerateTypescript

                @JvmInline value class UserId(val value: UUID)

                @GenerateTypescript
                data class Holder(val id: UserId)
                """,
            )
        val generated =
            generate(tmp, source, config = config("\"generateParsers\": true", mappingsWithParser))
        val ts = generated["domain/Ids.generated.ts"]!!
        assertTrue(ts.contains("export type UserId = NominalString<'UserId'>;"), ts)
        assertTrue(!ts.contains("parseUserId"), ts)
        assertTrue(
            ts.contains(
                """
                export function parseHolder(json: any): Holder {
                  return { ...json };
                }
                """
                    .trimIndent()
            ),
            ts,
        )
    }

    // -------------------- enums, cross-file references, cycles --------------------

    @Test
    fun `an enum gets no parser and a field of that type is left alone`(@TempDir tmp: Path) {
        val source =
            SourceFile.kotlin(
                "Role.kt",
                """
                package test.domain
                import kt2ts.annotation.GenerateTypescript

                enum class Role { User, Admin }

                @GenerateTypescript
                data class WithRole(val role: Role)
                """,
            )
        val generated =
            generate(tmp, source, config = config("\"generateParsers\": true", mappingsWithParser))
        val ts = generated["domain/Role.generated.ts"]!!
        assertTrue(!ts.contains("parseRole"), ts)
        assertTrue(ts.contains("export function parseWithRole(json: any): WithRole {"), ts)
        assertTrue(ts.contains("  return { ...json };"), ts)
    }

    @Test
    fun `a referenced type from another file is parsed and its parser imported`(
        @TempDir tmp: Path
    ) {
        val user =
            SourceFile.kotlin(
                "User.kt",
                """
                package test.domain
                import java.time.Instant
                import kt2ts.annotation.GenerateTypescript

                @GenerateTypescript
                data class User(val signupDate: Instant)
                """,
            )
        val page =
            SourceFile.kotlin(
                "Page.kt",
                """
                package test.query
                import test.domain.User
                import kt2ts.annotation.GenerateTypescript

                @GenerateTypescript
                data class Page(val users: List<User>, val current: User?)
                """,
            )
        val generated =
            generate(
                tmp,
                user,
                page,
                config = config("\"generateParsers\": true", mappingsWithParser),
            )
        val ts = generated["query/Page.generated.ts"]!!
        assertTrue(
            ts.contains("import { User, parseUser } from '@/generated/domain/User.generated';"),
            ts,
        )
        assertTrue(ts.contains("users: json.users.map((e: any) => parseUser(e)),"), ts)
        assertTrue(
            ts.contains("current: json.current == null ? undefined : parseUser(json.current),"),
            ts,
        )
    }

    @Test
    fun `types referencing each other neither loop at generation nor at load`(@TempDir tmp: Path) {
        val source =
            SourceFile.kotlin(
                "Tree.kt",
                """
                package test.domain
                import java.time.Instant
                import kt2ts.annotation.GenerateTypescript

                @GenerateTypescript
                data class Node(val at: Instant, val children: List<Node>, val leaf: Leaf?)

                data class Leaf(val parent: Node?)
                """,
            )
        val generated =
            generate(tmp, source, config = config("\"generateParsers\": true", mappingsWithParser))
        val ts = generated["domain/Tree.generated.ts"]!!
        assertTrue(ts.contains("children: json.children.map((e: any) => parseNode(e)),"), ts)
        assertTrue(
            ts.contains("parent: json.parent == null ? undefined : parseNode(json.parent),"),
            ts,
        )
    }

    // -------------------- manifest --------------------

    @Test
    fun `the manifest lists the parsers of the classes it declares`(@TempDir tmp: Path) {
        val source =
            SourceFile.kotlin(
                "Domain.kt",
                """
                package test.domain
                import java.time.Instant
                import kt2ts.annotation.GenerateTypescript

                @GenerateTypescript
                data class Event(val at: Instant)

                @GenerateTypescript
                enum class Role { User, Admin }
                """,
            )
        generate(
            tmp,
            source,
            config =
                config(
                    "\"generateParsers\": true",
                    "\"manifestOutput\": \"build/manifest.json\"",
                    mappingsWithParser,
                ),
        )
        val manifest = tmp.resolve("build/manifest.json").readText()
        assertTrue(manifest.contains("\"test.domain.Event\": \"parseEvent\""), manifest)
        // an enum has no parser: it must not claim one
        assertTrue(!manifest.contains("parseRole"), manifest)
    }

    @Test
    fun `without generateParsers the manifest has no parsers block`(@TempDir tmp: Path) {
        val source =
            SourceFile.kotlin(
                "Domain.kt",
                """
                package test.domain
                import java.time.Instant
                import kt2ts.annotation.GenerateTypescript

                @GenerateTypescript
                data class Event(val at: Instant)
                """,
            )
        generate(
            tmp,
            source,
            config = config("\"manifestOutput\": \"build/manifest.json\"", mappingsWithParser),
        )
        val manifest = tmp.resolve("build/manifest.json").readText()
        assertTrue(!manifest.contains("parsers"), manifest)
    }

    @Test
    fun `a type from another module is revived through the manifest parsers block`(
        @TempDir tmp: Path
    ) {
        tmp.resolve("build").createDirectories()
        tmp.resolve("build/shared.json")
            .writeText(
                """
                {
                  "version": 1,
                  "classes": {"other.domain.Shared": "@shared/generated/domain/Shared.generated"},
                  "parsers": {"other.domain.Shared": "parseShared"}
                }
                """
            )
        val source =
            SourceFile.kotlin(
                "Uses.kt",
                """
                package test.domain
                import kt2ts.annotation.GenerateTypescript

                @GenerateTypescript
                data class Uses(val shared: other.domain.Shared)
                """,
            )
        val shared =
            SourceFile.kotlin(
                "Shared.kt",
                """
                package other.domain
                class Shared(val name: String)
                """,
            )
        val generated =
            generate(
                tmp,
                source,
                shared,
                config =
                    config(
                        "\"generateParsers\": true",
                        "\"manifests\": [\"build/shared.json\"]",
                        mappingsWithParser,
                    ),
            )
        val ts = generated["domain/Uses.generated.ts"]!!
        assertTrue(
            ts.contains(
                "import { Shared, parseShared } from '@shared/generated/domain/Shared.generated';"
            ),
            ts,
        )
        assertTrue(ts.contains("shared: parseShared(json.shared),"), ts)
    }
}
