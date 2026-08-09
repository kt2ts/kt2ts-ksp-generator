package kt2ts.kspgenerator.utils

import kt2ts.kspgenerator.utils.ClassMapper.ClassMapping
import kt2ts.kspgenerator.utils.ParserWriter.Case
import kt2ts.kspgenerator.utils.ParserWriter.Conversion
import kt2ts.kspgenerator.utils.ParserWriter.Emitted
import kt2ts.kspgenerator.utils.ParserWriter.Field
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

internal class ParserWriterTest {

    private val instant = Conversion.Call("parseInstant", "domain/datetime.ts")
    private val user = Conversion.Call("parseUser", "generated/User.generated.ts")

    // -------------------- expressions --------------------

    @Test
    fun `a scalar needs no expression, the spread carries it`() {
        assertNull(ParserWriter.expression(Conversion.Identity, "json.mail"))
    }

    @Test
    fun `a mapped type with a parser is called with the raw value`() {
        assertEquals(
            "parseInstant(json.signupDate)",
            ParserWriter.expression(instant, "json.signupDate"),
        )
    }

    @Test
    fun `a nullable property normalizes null to undefined, as the declared type says`() {
        assertEquals(
            "json.signupDate == null ? undefined : parseInstant(json.signupDate)",
            ParserWriter.expression(Conversion.Nullable(instant, "undefined"), "json.signupDate"),
        )
    }

    @Test
    fun `a nullable scalar stays untouched, there is nothing to revive`() {
        // the null-to-undefined normalization only comes as a side effect of a conversion; a
        // property that needs none is left to the spread, exactly as before parsers existed
        assertNull(
            ParserWriter.expression(Conversion.Nullable(Conversion.Identity, "undefined"), "json.f")
        )
    }

    @Test
    fun `a list maps its elements`() {
        assertEquals(
            "json.users.map((e: any) => parseUser(e))",
            ParserWriter.expression(Conversion.Elements(user), "json.users"),
        )
    }

    @Test
    fun `a list of scalars needs no expression`() {
        assertNull(ParserWriter.expression(Conversion.Elements(Conversion.Identity), "json.tags"))
    }

    @Test
    fun `a nullable element keeps null, that is what the declared type says inside a generic`() {
        // `List<Instant?>` is declared `(Instant | null)[]`, not `(Instant | undefined)[]`
        assertEquals(
            "json.dates.map((e: any) => (e == null ? null : parseInstant(e)))",
            ParserWriter.expression(
                Conversion.Elements(Conversion.Nullable(instant, "null")),
                "json.dates",
            ),
        )
    }

    @Test
    fun `a map revives its values and leaves its keys alone`() {
        assertEquals(
            "Object.fromEntries(Object.entries(json.byId)" +
                ".map(([k, v]: [string, any]) => [k, parseUser(v)]))",
            ParserWriter.expression(Conversion.Values(user), "json.byId"),
        )
    }

    @Test
    fun `a pair revives the components that need it and indexes the others`() {
        assertEquals(
            "[parseInstant(json.range[0]), json.range[1]]",
            ParserWriter.expression(
                Conversion.Tuple(listOf(instant, Conversion.Identity)),
                "json.range",
            ),
        )
    }

    @Test
    fun `a pair of scalars needs no expression`() {
        assertNull(
            ParserWriter.expression(
                Conversion.Tuple(listOf(Conversion.Identity, Conversion.Identity)),
                "json.range",
            )
        )
    }

    @Test
    fun `nested generics never shadow a lambda parameter`() {
        // Map<UserId, List<User>>
        assertEquals(
            "Object.fromEntries(Object.entries(json.byUser)" +
                ".map(([k, v]: [string, any]) => [k, v.map((e2: any) => parseUser(e2))]))",
            ParserWriter.expression(Conversion.Values(Conversion.Elements(user)), "json.byUser"),
        )
    }

    @Test
    fun `deeply nested generics keep distinct parameters`() {
        // List<Map<UserId, List<User>>>
        assertEquals(
            "json.f.map((e: any) => Object.fromEntries(Object.entries(e)" +
                ".map(([k2, v2]: [string, any]) => [k2, v2.map((e3: any) => parseUser(e3))])))",
            ParserWriter.expression(
                Conversion.Elements(Conversion.Values(Conversion.Elements(user))),
                "json.f",
            ),
        )
    }

    // -------------------- emitted bodies --------------------

    @Test
    fun `a type with nothing to convert still gets a parser, the API stays uniform`() {
        assertEquals(
            """
            export function parseUserInfos(json: any): UserInfos {
              return { ...json };
            }
            """
                .trimIndent() + "\n\n",
            ParserWriter.emit(Emitted.Object("parseUserInfos", "UserInfos", "", emptyList())),
        )
    }

    @Test
    fun `a parser only overwrites the fields that need reviving`() {
        assertEquals(
            """
            export function parseAdminUserInfos(json: any): AdminUserInfos {
              return {
                ...json,
                signupDate: parseInstant(json.signupDate),
              };
            }
            """
                .trimIndent() + "\n\n",
            ParserWriter.emit(
                Emitted.Object(
                    "parseAdminUserInfos",
                    "AdminUserInfos",
                    "",
                    listOf(
                        Field("id", Conversion.Identity),
                        Field("mail", Conversion.Identity),
                        Field("signupDate", instant),
                    ),
                )
            ),
        )
    }

    @Test
    fun `a generic type binds its parameters on the function itself`() {
        assertEquals(
            """
            export function parseBox<T>(json: any): Box<T> {
              return { ...json };
            }
            """
                .trimIndent() + "\n\n",
            ParserWriter.emit(Emitted.Object("parseBox", "Box<T>", "<T>", emptyList())),
        )
    }

    @Test
    fun `a sealed type dispatches on its discriminator`() {
        assertEquals(
            """
            export function parseQuery(json: any): Query {
              switch (json.objectType) {
                case 'AdminGetUsersQuery':
                  return parseAdminGetUsersQuery(json);
                case 'GetUserStatusQuery':
                  return parseGetUserStatusQuery(json);
                default:
                  throw new Error('Unknown Query objectType: ' + json.objectType);
              }
            }
            """
                .trimIndent() + "\n\n",
            ParserWriter.emit(
                Emitted.Dispatch(
                    "parseQuery",
                    "Query",
                    "objectType",
                    listOf(
                        Case("AdminGetUsersQuery", "parseAdminGetUsersQuery", null),
                        Case("GetUserStatusQuery", "parseGetUserStatusQuery", null),
                    ),
                )
            ),
        )
    }

    @Test
    fun `a sealed type declaring another discriminator dispatches on that one`() {
        val emitted =
            ParserWriter.emit(
                Emitted.Dispatch("parseFoo", "Foo", "_type", listOf(Case("Bar", "parseBar", null)))
            )
        assertEquals(true, emitted.contains("switch (json._type) {"), emitted)
        assertEquals(
            true,
            emitted.contains("throw new Error('Unknown Foo _type: ' + json._type);"),
            emitted,
        )
    }

    @Test
    fun `a value class over a mapped type is revived as that type`() {
        assertEquals(
            """
            export function parseEventDate(json: any): EventDate {
              return parseInstant(json);
            }
            """
                .trimIndent() + "\n\n",
            ParserWriter.emit(Emitted.Alias("parseEventDate", "EventDate", instant)),
        )
    }

    // -------------------- imports --------------------

    @Test
    fun `every function a body calls is imported, nested ones included`() {
        assertEquals(
            listOf(
                ClassMapping("parseInstant", "domain/datetime.ts"),
                ClassMapping("parseUser", "generated/User.generated.ts"),
            ),
            ParserWriter.requiredImports(
                Emitted.Object(
                    "parseFoo",
                    "Foo",
                    "",
                    listOf(
                        Field("a", Conversion.Identity),
                        Field("b", Conversion.Nullable(instant, "undefined")),
                        Field("c", Conversion.Values(Conversion.Elements(user))),
                    ),
                )
            ),
        )
    }

    @Test
    fun `a same-file function is not imported`() {
        assertEquals(
            emptyList<ClassMapping>(),
            ParserWriter.requiredImports(
                Emitted.Dispatch(
                    "parseQuery",
                    "Query",
                    "objectType",
                    listOf(Case("Bar", "parseBar", null)),
                )
            ),
        )
    }

    @Test
    fun `a subtype living in another file is imported`() {
        assertEquals(
            listOf(ClassMapping("parseBar", "generated/Bar.generated.ts")),
            ParserWriter.requiredImports(
                Emitted.Dispatch(
                    "parseQuery",
                    "Query",
                    "objectType",
                    listOf(Case("Bar", "parseBar", "generated/Bar.generated.ts")),
                )
            ),
        )
    }
}
