package kt2ts.kspgenerator.utils

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kt2ts.kspgenerator.utils.ClassMapper.ClassMapping
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class Kt2TsConfigurationTest {

    private fun write(dir: Path, name: String, content: String): Path {
        val p = dir.resolve(name)
        p.writeText(content)
        return p
    }

    @Test
    fun `reads a flat mappings file`(@TempDir tmp: Path) {
        val p =
            write(
                tmp,
                "a.json",
                """{"java.time.Instant": "domain/datetime.ts", "java.util.UUID": "domain/uuid.ts"}""",
            )
        val mappings = Kt2TsConfiguration.readMappingsFile(p).files
        assertEquals(
            mapOf(
                "java.time.Instant" to "domain/datetime.ts",
                "java.util.UUID" to "domain/uuid.ts",
            ),
            mappings,
        )
    }

    @Test
    fun `extends a sibling file as a string`(@TempDir tmp: Path) {
        write(tmp, "base.json", """{"java.util.UUID": "shared/uuid.ts"}""")
        val p =
            write(
                tmp,
                "child.json",
                """{"extends": "base.json", "java.time.Instant": "domain/datetime.ts"}""",
            )
        val mappings = Kt2TsConfiguration.readMappingsFile(p).files
        assertEquals(
            mapOf(
                "java.util.UUID" to "shared/uuid.ts",
                "java.time.Instant" to "domain/datetime.ts",
            ),
            mappings,
        )
    }

    @Test
    fun `child mapping overrides extended one`(@TempDir tmp: Path) {
        write(tmp, "base.json", """{"java.util.UUID": "shared/uuid.ts"}""")
        val p =
            write(
                tmp,
                "child.json",
                """{"extends": "base.json", "java.util.UUID": "local/uuid.ts"}""",
            )
        val mappings = Kt2TsConfiguration.readMappingsFile(p).files
        assertEquals(mapOf("java.util.UUID" to "local/uuid.ts"), mappings)
    }

    @Test
    fun `extends an array of files, later overrides earlier`(@TempDir tmp: Path) {
        write(
            tmp,
            "a.json",
            """{"java.util.UUID": "from-a.ts", "java.time.Instant": "from-a.ts"}""",
        )
        write(tmp, "b.json", """{"java.util.UUID": "from-b.ts"}""")
        val p = write(tmp, "child.json", """{"extends": ["a.json", "b.json"]}""")
        val mappings = Kt2TsConfiguration.readMappingsFile(p).files
        assertEquals(
            mapOf("java.util.UUID" to "from-b.ts", "java.time.Instant" to "from-a.ts"),
            mappings,
        )
    }

    @Test
    fun `extends transitively`(@TempDir tmp: Path) {
        write(tmp, "grand.json", """{"java.util.UUID": "grand.ts"}""")
        write(tmp, "parent.json", """{"extends": "grand.json", "java.time.Instant": "parent.ts"}""")
        val p = write(tmp, "child.json", """{"extends": "parent.json"}""")
        val mappings = Kt2TsConfiguration.readMappingsFile(p).files
        assertEquals(
            mapOf("java.util.UUID" to "grand.ts", "java.time.Instant" to "parent.ts"),
            mappings,
        )
    }

    @Test
    fun `extends from a subdirectory resolves relative to file`(@TempDir tmp: Path) {
        Files.createDirectory(tmp.resolve("sub"))
        write(tmp, "sub/base.json", """{"java.util.UUID": "base.ts"}""")
        val p = write(tmp, "child.json", """{"extends": "sub/base.json"}""")
        val mappings = Kt2TsConfiguration.readMappingsFile(p).files
        assertEquals(mapOf("java.util.UUID" to "base.ts"), mappings)
    }

    @Test
    fun `direct cycle raises`(@TempDir tmp: Path) {
        val p = write(tmp, "self.json", """{"extends": "self.json"}""")
        assertThrows(IllegalArgumentException::class.java) {
            Kt2TsConfiguration.readMappingsFile(p)
        }
    }

    @Test
    fun `manifest file is read into a flat mapping`(@TempDir tmp: Path) {
        val p =
            write(
                tmp,
                "kt2ts-manifest.json",
                """{
                  "version": 1,
                  "classes": {
                    "lite.common.domain.Pdl": "@lite-eco/shared/generated/domain/enedis.generated",
                    "lite.common.domain.ApiPartnerId": "@lite-eco/shared/generated/domain/ids.generated"
                  }
                }""",
            )
        val mappings = Kt2TsConfiguration.readManifests(p.toString()).files
        assertEquals(
            mapOf(
                "lite.common.domain.Pdl" to "@lite-eco/shared/generated/domain/enedis.generated",
                "lite.common.domain.ApiPartnerId" to
                    "@lite-eco/shared/generated/domain/ids.generated",
            ),
            mappings,
        )
    }

    @Test
    fun `several manifest files merge, later overrides earlier`(@TempDir tmp: Path) {
        val a = write(tmp, "a.json", """{"classes": {"X": "from-a", "Y": "from-a"}}""")
        val b = write(tmp, "b.json", """{"classes": {"Y": "from-b"}}""")
        val mappings = Kt2TsConfiguration.readManifests("$a, $b").files
        assertEquals(mapOf("X" to "from-a", "Y" to "from-b"), mappings)
    }

    @Test
    fun `missing manifest is skipped, does not throw`(@TempDir tmp: Path) {
        val missing = tmp.resolve("does-not-exist.json")
        val mappings = Kt2TsConfiguration.readManifests(missing.toString()).files
        assertEquals(emptyMap<String, String>(), mappings)
    }

    @Test
    fun `null or blank manifests option yields empty map`() {
        assertEquals(emptyMap<String, String>(), Kt2TsConfiguration.readManifests(null).files)
        assertEquals(emptyMap<String, String>(), Kt2TsConfiguration.readManifests("").files)
        assertEquals(emptyMap<String, String>(), Kt2TsConfiguration.readManifests("   ").files)
    }

    // -------------------- kt2ts:config single-file --------------------

    @Test
    fun `config file populates all settings`(@TempDir tmp: Path) {
        write(
            tmp,
            "kt2ts.json",
            """
            {
              "clientDirectory": ".",
              "dropPackagePrefix": "lite.web",
              "absoluteImport": true,
              "absoluteImportPrefix": "@lite-eco/web",
              "nestedClassSeparator": "_",
              "discriminatorProperty": "_type",
              "mapClass": "Record",
              "nominalStringMappings": ["lite.common.domain.LiteId"],
              "nominalStringImport": "@lite-eco/shared/utils/nominal-class",
              "enumValues": "domain/enum-values.ts",
              "mappings": { "java.util.UUID": "domain/uuid.ts" }
            }
            """,
        )
        val cfg =
            Kt2TsConfiguration.init(mapOf("kt2ts:config" to tmp.resolve("kt2ts.json").toString()))
        assertEquals(tmp.toRealPath(), cfg.clientDirectory.toRealPath())
        assertEquals("lite.web", cfg.dropPackagePrefix)
        assertEquals(true, cfg.absoluteImport)
        assertEquals("@lite-eco/web", cfg.absoluteImportPrefix)
        assertEquals("_", cfg.nestedClassSeparator)
        assertEquals("_type", cfg.discriminatorProperty)
        assertEquals("Record", cfg.mapClass)
        assertEquals(setOf("lite.common.domain.LiteId"), cfg.nominalStringMappings)
        assertEquals("@lite-eco/shared/utils/nominal-class", cfg.nominalStringImport)
        assertEquals("domain/enum-values.ts", cfg.enumValues)
        assertEquals(mapOf("java.util.UUID" to "domain/uuid.ts"), cfg.mappings)
    }

    @Test
    fun `enumValues defaults to null when absent`(@TempDir tmp: Path) {
        write(tmp, "kt2ts.json", """{"clientDirectory": "."}""")
        val cfg =
            Kt2TsConfiguration.init(mapOf("kt2ts:config" to tmp.resolve("kt2ts.json").toString()))
        assertEquals(null, cfg.enumValues)
    }

    @Test
    fun `enumValues can be set via a KSP arg`(@TempDir tmp: Path) {
        write(tmp, "kt2ts.json", """{"clientDirectory": "."}""")
        val cfg =
            Kt2TsConfiguration.init(
                mapOf(
                    "kt2ts:config" to tmp.resolve("kt2ts.json").toString(),
                    "kt2ts:enumValues" to "domain/enum-values.ts",
                )
            )
        assertEquals("domain/enum-values.ts", cfg.enumValues)
    }

    @Test
    fun `config paths are resolved relative to the config file`(@TempDir tmp: Path) {
        Files.createDirectories(tmp.resolve("apps/web"))
        Files.createDirectories(tmp.resolve("packages/shared"))
        write(
            tmp,
            "apps/web/kt2ts.json",
            """
            {
              "clientDirectory": ".",
              "manifestOutput": "build/kt2ts-manifest.json",
              "manifests": ["../../packages/shared/kt2ts-manifest.json"]
            }
            """,
        )
        write(
            tmp,
            "packages/shared/kt2ts-manifest.json",
            """{"classes": {"lite.common.domain.Pdl": "@lite-eco/shared/generated/domain/enedis.generated"}}""",
        )
        val cfg =
            Kt2TsConfiguration.init(
                mapOf("kt2ts:config" to tmp.resolve("apps/web/kt2ts.json").toString())
            )
        val realTmp = tmp.toRealPath()
        assertEquals(realTmp.resolve("apps/web"), cfg.clientDirectory)
        assertEquals(
            realTmp.resolve("apps/web/build/kt2ts-manifest.json").normalize().toString(),
            cfg.manifestOutput?.absolutePath,
        )
        assertEquals(
            mapOf("lite.common.domain.Pdl" to "@lite-eco/shared/generated/domain/enedis.generated"),
            cfg.mappings,
        )
    }

    @Test
    fun `config extends merges scalars and deep-merges mappings`(@TempDir tmp: Path) {
        write(
            tmp,
            "defaults.json",
            """
            {
              "clientDirectory": ".",
              "absoluteImport": true,
              "mapClass": "Record",
              "mappings": {
                "java.util.UUID": "domain/uuid.ts",
                "java.time.Instant": "domain/datetime.ts"
              }
            }
            """,
        )
        write(
            tmp,
            "child.json",
            """
            {
              "extends": "defaults.json",
              "dropPackagePrefix": "lite.web",
              "mappings": {
                "java.time.Instant": "shared/date.ts",
                "lite.web.domain.Foo": "interfaces.ts"
              }
            }
            """,
        )
        val cfg =
            Kt2TsConfiguration.init(mapOf("kt2ts:config" to tmp.resolve("child.json").toString()))
        assertEquals("lite.web", cfg.dropPackagePrefix)
        assertEquals(true, cfg.absoluteImport)
        assertEquals("Record", cfg.mapClass)
        assertEquals(
            mapOf(
                "java.util.UUID" to "domain/uuid.ts",
                "java.time.Instant" to "shared/date.ts",
                "lite.web.domain.Foo" to "interfaces.ts",
            ),
            cfg.mappings,
        )
    }

    @Test
    fun `KSP arg overrides config file value`(@TempDir tmp: Path) {
        write(tmp, "kt2ts.json", """{"clientDirectory": ".", "dropPackagePrefix": "lite.web"}""")
        val cfg =
            Kt2TsConfiguration.init(
                mapOf(
                    "kt2ts:config" to tmp.resolve("kt2ts.json").toString(),
                    "kt2ts:dropPackagePrefix" to "lite.override",
                )
            )
        assertEquals("lite.override", cfg.dropPackagePrefix)
    }

    @Test
    fun `config mappings can point to an external file`(@TempDir tmp: Path) {
        write(tmp, "mappings.json", """{"java.util.UUID": "domain/uuid.ts"}""")
        write(tmp, "kt2ts.json", """{"clientDirectory": ".", "mappings": "mappings.json"}""")
        val cfg =
            Kt2TsConfiguration.init(mapOf("kt2ts:config" to tmp.resolve("kt2ts.json").toString()))
        assertEquals(mapOf("java.util.UUID" to "domain/uuid.ts"), cfg.mappings)
    }

    @Test
    fun `config extends cycle raises`(@TempDir tmp: Path) {
        write(tmp, "a.json", """{"extends": "b.json"}""")
        write(tmp, "b.json", """{"extends": "a.json"}""")
        assertThrows(IllegalArgumentException::class.java) {
            Kt2TsConfiguration.loadConfigFile(tmp.resolve("a.json"))
        }
    }

    @Test
    fun `indirect cycle raises`(@TempDir tmp: Path) {
        write(tmp, "a.json", """{"extends": "b.json"}""")
        val p = write(tmp, "b.json", """{"extends": "a.json"}""")
        assertThrows(IllegalArgumentException::class.java) {
            Kt2TsConfiguration.readMappingsFile(p)
        }
    }

    // -------------------- manifestsDir (auto-discovery) --------------------

    @Test
    fun `manifestsDir derives manifestOutput and auto-discovers siblings`(@TempDir tmp: Path) {
        Files.createDirectories(tmp.resolve("build/kt2ts"))
        write(
            tmp,
            "build/kt2ts/shared.json",
            """{"classes": {"lite.common.domain.Pdl": "@lite-eco/shared/generated/domain/enedis.generated"}}""",
        )
        write(
            tmp,
            "build/kt2ts/web.json",
            """{"classes": {"lite.web.domain.Foo": "@lite-eco/web/generated/domain/foo.generated"}}""",
        )
        write(
            tmp,
            "kt2ts.json",
            """
            {
              "clientDirectory": ".",
              "absoluteImport": true,
              "absoluteImportPrefix": "@lite-eco/pro",
              "manifestsDir": "build/kt2ts"
            }
            """,
        )
        val cfg =
            Kt2TsConfiguration.init(
                mapOf(
                    "kt2ts:config" to tmp.resolve("kt2ts.json").toString(),
                    "kt2ts:target" to "pro",
                )
            )
        val realTmp = tmp.toRealPath()
        assertEquals(
            realTmp.resolve("build/kt2ts/pro.json").normalize().toString(),
            cfg.manifestOutput?.absolutePath,
        )
        assertEquals(
            mapOf(
                "lite.common.domain.Pdl" to "@lite-eco/shared/generated/domain/enedis.generated",
                "lite.web.domain.Foo" to "@lite-eco/web/generated/domain/foo.generated",
            ),
            cfg.mappings,
        )
    }

    @Test
    fun `manifestsDir skips the module's own manifest`(@TempDir tmp: Path) {
        Files.createDirectories(tmp.resolve("build/kt2ts"))
        write(
            tmp,
            "build/kt2ts/shared.json",
            """{"classes": {"lite.common.domain.Own": "@lite-eco/shared/generated/own"}}""",
        )
        write(
            tmp,
            "kt2ts.json",
            """{"clientDirectory": ".", "absoluteImport": true, "absoluteImportPrefix": "@lite-eco/shared", "manifestsDir": "build/kt2ts"}""",
        )
        val cfg =
            Kt2TsConfiguration.init(
                mapOf(
                    "kt2ts:config" to tmp.resolve("kt2ts.json").toString(),
                    "kt2ts:target" to "shared",
                )
            )
        assertEquals(emptyMap<String, String>(), cfg.mappings)
    }

    // -------------------- nominalNumberMappings --------------------

    @Test
    fun `config reads nominalNumber mappings and import`(@TempDir tmp: Path) {
        write(
            tmp,
            "kt2ts.json",
            """
            {
              "clientDirectory": ".",
              "nominalStringMappings": ["lite.common.domain.LiteId"],
              "nominalNumberMappings": ["lite.common.domain.SomeNumberId", "lite.common.domain.Other"],
              "nominalNumberImport": "@lite-eco/shared/utils/nominal-class"
            }
            """,
        )
        val cfg =
            Kt2TsConfiguration.init(mapOf("kt2ts:config" to tmp.resolve("kt2ts.json").toString()))
        assertEquals(setOf("lite.common.domain.LiteId"), cfg.nominalStringMappings)
        assertEquals(
            setOf("lite.common.domain.SomeNumberId", "lite.common.domain.Other"),
            cfg.nominalNumberMappings,
        )
        assertEquals("@lite-eco/shared/utils/nominal-class", cfg.nominalNumberImport)
    }

    @Test
    fun `nominalNumber mappings default to empty`(@TempDir tmp: Path) {
        write(tmp, "kt2ts.json", """{"clientDirectory": "."}""")
        val cfg =
            Kt2TsConfiguration.init(mapOf("kt2ts:config" to tmp.resolve("kt2ts.json").toString()))
        assertEquals(emptySet<String>(), cfg.nominalNumberMappings)
        assertEquals(null, cfg.nominalNumberImport)
    }

    // -------------------- kt2ts:target (single-file multi-target) --------------------

    @Test
    fun `target merges over common, deep-merges mappings, resolves paths`(@TempDir tmp: Path) {
        Files.createDirectories(tmp.resolve("packages/shared"))
        Files.createDirectories(tmp.resolve("apps/pro"))
        write(
            tmp,
            "kt2ts.json",
            """
            {
              "absoluteImport": true,
              "mapClass": "Record",
              "mappings": { "common.Shared": "shared.ts" },
              "targets": {
                "shared": {
                  "clientDirectory": "packages/shared",
                  "dropPackagePrefix": "lite.common",
                  "absoluteImportPrefix": "@lite-eco/shared",
                  "manifestOutput": "build/kt2ts/shared.json",
                  "mappings": { "java.util.UUID": "domain/uuid.ts" }
                },
                "pro": {
                  "clientDirectory": "apps/pro",
                  "dropPackagePrefix": "lite.pro",
                  "absoluteImportPrefix": "@lite-eco/pro"
                }
              }
            }
            """,
        )
        val realTmp = tmp.toRealPath()

        val shared =
            Kt2TsConfiguration.init(
                mapOf(
                    "kt2ts:config" to tmp.resolve("kt2ts.json").toString(),
                    "kt2ts:target" to "shared",
                )
            )
        assertEquals(realTmp.resolve("packages/shared"), shared.clientDirectory)
        assertEquals("lite.common", shared.dropPackagePrefix)
        assertEquals("@lite-eco/shared", shared.absoluteImportPrefix)
        assertEquals("Record", shared.mapClass) // inherited from common
        assertEquals(
            realTmp.resolve("build/kt2ts/shared.json").normalize().toString(),
            shared.manifestOutput?.absolutePath,
        )
        // common mapping + target mapping deep-merge
        assertEquals(
            mapOf("common.Shared" to "shared.ts", "java.util.UUID" to "domain/uuid.ts"),
            shared.mappings,
        )

        val pro =
            Kt2TsConfiguration.init(
                mapOf(
                    "kt2ts:config" to tmp.resolve("kt2ts.json").toString(),
                    "kt2ts:target" to "pro",
                )
            )
        assertEquals(realTmp.resolve("apps/pro"), pro.clientDirectory)
        assertEquals("lite.pro", pro.dropPackagePrefix)
        assertEquals(mapOf("common.Shared" to "shared.ts"), pro.mappings)
    }

    // -------------------- generateParsers / object form of mappings --------------------

    @Test
    fun `generateParsers defaults to false`(@TempDir tmp: Path) {
        write(tmp, "kt2ts.json", """{"clientDirectory": "."}""")
        val cfg =
            Kt2TsConfiguration.init(mapOf("kt2ts:config" to tmp.resolve("kt2ts.json").toString()))
        assertEquals(false, cfg.generateParsers)
        assertEquals(emptyMap<String, ClassMapping>(), cfg.parsers)
    }

    @Test
    fun `mapping object form declares a parser, string form still works`(@TempDir tmp: Path) {
        write(
            tmp,
            "kt2ts.json",
            """
            {
              "clientDirectory": ".",
              "generateParsers": true,
              "mappings": {
                "java.util.UUID": "domain/uuid.ts",
                "java.time.Instant": {
                  "tsFile": "domain/datetime.ts",
                  "parser": "parseInstant"
                }
              }
            }
            """,
        )
        val cfg =
            Kt2TsConfiguration.init(mapOf("kt2ts:config" to tmp.resolve("kt2ts.json").toString()))
        assertEquals(true, cfg.generateParsers)
        assertEquals(
            mapOf(
                "java.util.UUID" to "domain/uuid.ts",
                "java.time.Instant" to "domain/datetime.ts",
            ),
            cfg.mappings,
        )
        assertEquals(
            mapOf("java.time.Instant" to ClassMapping("parseInstant", "domain/datetime.ts")),
            cfg.parsers,
        )
    }

    @Test
    fun `parserTsFile overrides where the parser is imported from`(@TempDir tmp: Path) {
        write(
            tmp,
            "kt2ts.json",
            """
            {
              "clientDirectory": ".",
              "mappings": {
                "java.time.Instant": {
                  "tsFile": "domain/datetime.ts",
                  "parser": "parseInstant",
                  "parserTsFile": "domain/datetime-parsers.ts"
                }
              }
            }
            """,
        )
        val cfg =
            Kt2TsConfiguration.init(mapOf("kt2ts:config" to tmp.resolve("kt2ts.json").toString()))
        assertEquals(mapOf("java.time.Instant" to "domain/datetime.ts"), cfg.mappings)
        assertEquals(
            mapOf(
                "java.time.Instant" to ClassMapping("parseInstant", "domain/datetime-parsers.ts")
            ),
            cfg.parsers,
        )
    }

    @Test
    fun `mapping object without tsFile raises`(@TempDir tmp: Path) {
        write(
            tmp,
            "kt2ts.json",
            """{"clientDirectory": ".", "mappings": {"java.time.Instant": {"parser": "x"}}}""",
        )
        assertThrows(IllegalArgumentException::class.java) {
            Kt2TsConfiguration.init(mapOf("kt2ts:config" to tmp.resolve("kt2ts.json").toString()))
        }
    }

    @Test
    fun `both mapping forms survive extends, per-key`(@TempDir tmp: Path) {
        write(
            tmp,
            "defaults.json",
            """
            {
              "clientDirectory": ".",
              "mappings": {
                "java.util.UUID": "domain/uuid.ts",
                "java.time.Instant": {"tsFile": "domain/datetime.ts", "parser": "parseInstant"},
                "java.time.LocalDate": {"tsFile": "domain/datetime.ts", "parser": "parseLocalDate"}
              }
            }
            """,
        )
        val p =
            write(
                tmp,
                "child.json",
                """
                {
                  "extends": "defaults.json",
                  "mappings": {
                    "java.time.LocalDate": "shared/date.ts",
                    "java.time.ZoneId": {"tsFile": "domain/datetime.ts", "parser": "parseZoneId"}
                  }
                }
                """,
            )
        val cfg = Kt2TsConfiguration.init(mapOf("kt2ts:config" to p.toString()))
        assertEquals(
            mapOf(
                "java.util.UUID" to "domain/uuid.ts",
                "java.time.Instant" to "domain/datetime.ts",
                // the child restated the key with the string form: it wins wholesale, parser
                // included — a mapping key is merged as one value, never field by field
                "java.time.LocalDate" to "shared/date.ts",
                "java.time.ZoneId" to "domain/datetime.ts",
            ),
            cfg.mappings,
        )
        assertEquals(
            mapOf(
                "java.time.Instant" to ClassMapping("parseInstant", "domain/datetime.ts"),
                "java.time.ZoneId" to ClassMapping("parseZoneId", "domain/datetime.ts"),
            ),
            cfg.parsers,
        )
    }

    @Test
    fun `target mappings merge parsers over common ones`(@TempDir tmp: Path) {
        write(
            tmp,
            "kt2ts.json",
            """
            {
              "clientDirectory": ".",
              "generateParsers": true,
              "mappings": {
                "java.time.Instant": {"tsFile": "domain/datetime.ts", "parser": "parseInstant"}
              },
              "targets": {
                "web": {
                  "mappings": {
                    "java.time.LocalDate": {"tsFile": "domain/datetime.ts", "parser": "parseLocalDate"}
                  }
                }
              }
            }
            """,
        )
        val cfg =
            Kt2TsConfiguration.init(
                mapOf(
                    "kt2ts:config" to tmp.resolve("kt2ts.json").toString(),
                    "kt2ts:target" to "web",
                )
            )
        assertEquals(
            mapOf(
                "java.time.Instant" to ClassMapping("parseInstant", "domain/datetime.ts"),
                "java.time.LocalDate" to ClassMapping("parseLocalDate", "domain/datetime.ts"),
            ),
            cfg.parsers,
        )
    }

    @Test
    fun `external mappings file supports the object form`(@TempDir tmp: Path) {
        write(
            tmp,
            "mappings.json",
            """
            {
              "java.util.UUID": "domain/uuid.ts",
              "java.time.Instant": {"tsFile": "domain/datetime.ts", "parser": "parseInstant"}
            }
            """,
        )
        val entries = Kt2TsConfiguration.readMappingsFile(tmp.resolve("mappings.json"))
        assertEquals(
            mapOf(
                "java.util.UUID" to "domain/uuid.ts",
                "java.time.Instant" to "domain/datetime.ts",
            ),
            entries.files,
        )
        assertEquals(
            mapOf("java.time.Instant" to ClassMapping("parseInstant", "domain/datetime.ts")),
            entries.parsers,
        )
    }

    // -------------------- manifest `parsers` block --------------------

    @Test
    fun `manifest parsers block resolves against the classes block`(@TempDir tmp: Path) {
        val p =
            write(
                tmp,
                "shared.json",
                """
                {
                  "version": 1,
                  "classes": {
                    "lite.common.domain.Foo": "@lite-eco/shared/generated/domain/Foo.generated",
                    "lite.common.domain.Color": "@lite-eco/shared/generated/domain/Color.generated"
                  },
                  "parsers": { "lite.common.domain.Foo": "parseFoo" }
                }
                """,
            )
        val entries = Kt2TsConfiguration.readManifests(p.toString())
        assertEquals(
            mapOf(
                "lite.common.domain.Foo" to
                    ClassMapping("parseFoo", "@lite-eco/shared/generated/domain/Foo.generated")
            ),
            entries.parsers,
        )
    }

    @Test
    fun `manifest without a parsers block yields no parser`(@TempDir tmp: Path) {
        val p = write(tmp, "shared.json", """{"classes": {"X": "@shared/x"}}""")
        assertEquals(
            emptyMap<String, ClassMapping>(),
            Kt2TsConfiguration.readManifests(p.toString()).parsers,
        )
    }

    @Test
    fun `manifest parser without a matching class entry is skipped`(@TempDir tmp: Path) {
        val p =
            write(
                tmp,
                "shared.json",
                """{"classes": {"X": "@shared/x"}, "parsers": {"Y": "parseY"}}""",
            )
        assertEquals(
            emptyMap<String, ClassMapping>(),
            Kt2TsConfiguration.readManifests(p.toString()).parsers,
        )
    }

    @Test
    fun `manifest parsers are auto-discovered through manifestsDir`(@TempDir tmp: Path) {
        Files.createDirectories(tmp.resolve("build/kt2ts"))
        write(
            tmp,
            "build/kt2ts/shared.json",
            """
            {
              "classes": {"lite.common.domain.Foo": "@lite-eco/shared/generated/domain/Foo.generated"},
              "parsers": {"lite.common.domain.Foo": "parseFoo"}
            }
            """,
        )
        write(
            tmp,
            "kt2ts.json",
            """
            {
              "clientDirectory": ".",
              "generateParsers": true,
              "absoluteImport": true,
              "absoluteImportPrefix": "@lite-eco/web",
              "manifestsDir": "build/kt2ts"
            }
            """,
        )
        val cfg =
            Kt2TsConfiguration.init(
                mapOf(
                    "kt2ts:config" to tmp.resolve("kt2ts.json").toString(),
                    "kt2ts:target" to "web",
                )
            )
        assertEquals(
            mapOf(
                "lite.common.domain.Foo" to
                    ClassMapping("parseFoo", "@lite-eco/shared/generated/domain/Foo.generated")
            ),
            cfg.parsers,
        )
    }

    @Test
    fun `unknown target raises`(@TempDir tmp: Path) {
        write(tmp, "kt2ts.json", """{"targets": {"shared": {"clientDirectory": "."}}}""")
        assertThrows(IllegalArgumentException::class.java) {
            Kt2TsConfiguration.init(
                mapOf(
                    "kt2ts:config" to tmp.resolve("kt2ts.json").toString(),
                    "kt2ts:target" to "nope",
                )
            )
        }
    }

    @Test
    fun `target without a targets block is allowed (used only for manifest naming)`(
        @TempDir tmp: Path
    ) {
        write(tmp, "kt2ts.json", """{"clientDirectory": ".", "dropPackagePrefix": "lite.web"}""")
        val cfg =
            Kt2TsConfiguration.init(
                mapOf(
                    "kt2ts:config" to tmp.resolve("kt2ts.json").toString(),
                    "kt2ts:target" to "web",
                )
            )
        assertEquals("lite.web", cfg.dropPackagePrefix)
    }
}
