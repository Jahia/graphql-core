package org.jahia.modules.graphql.provider.dxm.versioning;

import graphql.GraphQLContext;
import graphql.execution.AbortExecutionException;
import graphql.language.Definition;
import graphql.language.Document;
import graphql.language.FragmentDefinition;
import graphql.language.OperationDefinition;
import graphql.parser.Parser;
import graphql.parser.ParserEnvironment;
import graphql.parser.ParserOptions;
import graphql.schema.DataFetchingEnvironment;
import org.jahia.modules.graphql.provider.dxm.node.GqlJcrPropertyType;
import org.jahia.modules.graphql.provider.dxm.node.GqlJcrQuery;
import org.jahia.modules.graphql.provider.dxm.node.NodeQueryExtensions;
import org.jahia.services.content.JCRNodeWrapper;
import org.jahia.services.content.JCRSessionWrapper;
import org.jahia.services.content.nodetypes.ExtendedPropertyDefinition;
import org.jahia.services.usermanager.JahiaUser;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.invocation.Invocation;

import javax.jcr.ItemNotFoundException;
import javax.jcr.Node;
import javax.jcr.PathNotFoundException;
import javax.jcr.PropertyType;
import javax.jcr.RepositoryException;
import javax.jcr.Value;
import javax.jcr.ValueFactory;
import javax.jcr.ValueFormatException;
import javax.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

/**
 * Covers the decision that {@link JcrVersionSessions} takes when an operation starts, with a fake of the version
 * sessions of core.
 */
public class JcrVersionSessionsTest {

    private static final String OPERATION_ID = "0b1f7d6c-2f7e-4b8e-9a3c-5d2e1f0a9b8c";
    private static final String NODE_ID = "5a1c3f4e-8d2b-4c6a-9e7f-1b2d3c4e5f6a";
    private static final String TARGET_ID = "6b2d4f5a-9e3c-4d7b-8f1a-2c3e4d5f6a7b";
    private static final String TEMPLATE_ID = "7c3e5a6b-af4d-4e8c-9a2b-3d4f5e6a7b8c";

    private FakeVersionApi api;
    private JcrVersionSessions versionSessions;
    private HttpServletRequest request;
    private GraphQLContext context;

    @Before
    public void setUp() throws RepositoryException {
        api = new FakeVersionApi();
        api.user = user("editor");
        api.editSession = editSession();
        versionSessions = new JcrVersionSessions(api);
        request = request();
        context = GraphQLContext.newContext().build();
    }

    @After
    public void tearDown() {
        versionSessions.resumeVersion(null);
    }

    @Test
    public void plainQueryOpensNoVersion() {
        begin("{ jcr { nodeByPath(path: \"/sites\") { name } } }", Collections.emptyMap());

        assertFalse(versionSessions.isOpened(context));
        assertNull(api.selector);
        assertNull(versionSessions.currentVersion());
        versionSessions.checkOperation(context);
    }

    @Test
    public void versionAtOpensTheVersionOfTheOperation() {
        begin("{ jcr(versionAt: 1700000000000) { nodeByPath(path: \"/sites\") { name } } }", Collections.emptyMap());

        assertTrue(versionSessions.isOpened(context));
        assertEquals("at:" + Instant.ofEpochMilli(1700000000000L), api.selector);
        assertEquals(api.selector, versionSessions.currentVersion());
        versionSessions.checkOperation(context);
    }

    @Test
    public void versionAtReadsAVariable() {
        begin("query Q($at: Long) { jcr(versionAt: $at) { workspace } }", Collections.singletonMap("at", 1000L));

        assertTrue(versionSessions.isOpened(context));
        assertEquals("at:" + Instant.ofEpochMilli(1000L), api.selector);
    }

    @Test
    public void versionAtReadsAStringLiteral() {
        // The Long scalar of the schema accepts a string literal.
        begin("{ jcr(versionAt: \"1000\") { workspace } }", Collections.emptyMap());

        assertTrue(versionSessions.isOpened(context));
        assertEquals("at:" + Instant.ofEpochMilli(1000L), api.selector);
    }

    @Test
    public void theFourArgumentRootStillReadsTheWorkspace() {
        DataFetchingEnvironment environment = mock(DataFetchingEnvironment.class);
        when(environment.getGraphQlContext()).thenReturn(context);

        // The signature that graphql-core 3.13.0 exports, for a module compiled against it.
        GqlJcrQuery query = NodeQueryExtensions.getJcr(NodeQueryExtensions.Workspace.EDIT, null, null, environment);

        assertEquals(NodeQueryExtensions.Workspace.EDIT, query.getWorkspace());
    }

    @Test
    public void versionAtThatIsNotANumberFails() {
        assertQueryRefused("{ jcr(versionAt: \"yesterday\") { workspace } }",
                "versionAt is not a date in milliseconds since the epoch: yesterday");
    }

    @Test
    public void nullVersionAtOpensNoVersion() {
        begin("query Q($at: Long) { jcr(versionAt: $at) { workspace } other }", Collections.singletonMap("at", null));

        assertFalse(versionSessions.isOpened(context));
        assertNull(api.selector);
        versionSessions.checkOperation(context);
    }

    @Test
    public void versionOperationOpensAnOperationThatTheUserCanSee() {
        begin("{ jcr(versionOperation: \"" + OPERATION_ID + "\") { workspace } }", Collections.emptyMap());

        assertTrue(versionSessions.isOpened(context));
        assertEquals("op:" + OPERATION_ID, api.selector);
        assertEquals(1, api.checks);
    }

    @Test
    public void unknownOperationFailsClearsTheVersionAndLetsTheNextOperationRun() {
        api.canShow = false;

        begin("{ jcr(versionOperation: \"" + OPERATION_ID + "\") { workspace } }", Collections.emptyMap());

        assertRefused("No version that you can read carries the operation " + OPERATION_ID);
        assertNull(api.selector);
        assertNull(versionSessions.currentVersion());

        context = GraphQLContext.newContext().build();
        begin("{ jcr { workspace } }", Collections.emptyMap());

        versionSessions.checkOperation(context);
    }

    @Test
    public void operationThatIsNotAUuidFails() {
        begin("{ jcr(versionOperation: \"not-a-uuid\") { workspace } }", Collections.emptyMap());

        assertRefused("versionOperation is not a UUID: not-a-uuid");
    }

    @Test
    public void bothArgumentsFail() {
        begin("{ jcr(versionAt: 1, versionOperation: \"" + OPERATION_ID + "\") { workspace } }", Collections.emptyMap());

        assertRefused("A query reads a version with versionAt or with versionOperation, not with both");
    }

    @Test
    public void liveWorkspaceFails() {
        begin("{ jcr(workspace: LIVE, versionAt: 1) { workspace } }", Collections.emptyMap());

        assertRefused("A query reads a version in the EDIT workspace only");
    }

    @Test
    public void liveWorkspaceInAVariableFails() {
        Map<String, Object> variables = new HashMap<>();
        variables.put("ws", NodeQueryExtensions.Workspace.LIVE);
        begin("query Q($ws: Workspace) { jcr(workspace: $ws, versionAt: 1) { workspace } }", variables);

        assertRefused("A query reads a version in the EDIT workspace only");
    }

    @Test
    public void anotherRootFieldFails() {
        begin("{ jcr(versionAt: 1) { workspace } currentUser { name } }", Collections.emptyMap());

        assertRefused("A query that reads a version selects the jcr field alone at its root");
    }

    @Test
    public void rootFieldsOfAFragmentCount() {
        begin("query { ...Root } fragment Root on Query { jcr(versionAt: 1) { workspace } currentUser { name } }",
                Collections.emptyMap());

        assertRefused("A query that reads a version selects the jcr field alone at its root");
    }

    @Test
    public void versionInAFragmentOpensTheVersion() {
        begin("query { ... on Query { ...Root } } fragment Root on Query { jcr(versionAt: 1) { workspace } }",
                Collections.emptyMap());

        assertTrue(versionSessions.isOpened(context));
    }

    @Test(timeout = 5000)
    public void aNestOfFragmentSpreadsIsReadOnce() {
        // Each fragment spreads the next one twice, so an expansion of every spread would make 2^40 calls.
        StringBuilder document = new StringBuilder("query { jcr(versionAt: 1) { workspace } ...F0 }");
        for (int i = 0; i < 40; i++) {
            document.append(" fragment F").append(i).append(" on Query { ...F").append(i + 1).append(" ...F").append(i + 1).append(" }");
        }
        document.append(" fragment F40 on Query { __typename }");

        begin(document.toString(), Collections.emptyMap());

        assertRefused("A query that reads a version selects the jcr field alone at its root");
    }

    @Test
    public void jahiaWithoutVersionSessionsFails() {
        versionSessions = new JcrVersionSessions(null);

        begin("{ jcr(versionAt: 1) { workspace } }", Collections.emptyMap());

        assertRefused("Reading a version needs Jahia 8.2.4 or later");
    }

    @Test
    public void operationWithoutARequestFails() {
        request = null;

        begin("{ jcr(versionAt: 1) { workspace } }", Collections.emptyMap());

        assertRefused("Reading a version needs an HTTP request");
    }

    @Test
    public void guestFails() {
        api.user = user("guest");

        begin("{ jcr(versionAt: 1) { workspace } }", Collections.emptyMap());

        assertRefused("A guest cannot read a version");
        assertNull(api.selector);
    }

    @Test
    public void versionOfAnotherCallerFails() {
        api.requested = true;

        begin("{ jcr(versionAt: 1) { workspace } }", Collections.emptyMap());

        assertRefused("This request already shows a version");
        assertNull(api.selector);
    }

    @Test
    public void queryInsideARenderFails() {
        api.rendering = true;

        begin("{ jcr(versionAt: 1) { workspace } }", Collections.emptyMap());

        assertRefused("A query that runs inside a render cannot read a version");
        assertNull(api.selector);
    }

    @Test
    public void aFailureOfCoreRefusesTheVersionAndClearsIt() {
        api.failOnCheck = true;

        begin("{ jcr(versionOperation: \"" + OPERATION_ID + "\") { workspace } }", Collections.emptyMap());

        assertRefused("The version of this query could not open");
        assertNull(api.selector);
        assertNull(versionSessions.currentVersion());
    }

    @Test
    public void operationAfterAVersionInTheSameRequestFails() {
        begin("{ jcr(versionAt: 1) { workspace } }", Collections.emptyMap());
        assertTrue(versionSessions.isOpened(context));

        context = GraphQLContext.newContext().build();
        begin("mutation { jcr { mutateNode(pathOrId: \"/sites\") { delete } } }", Collections.emptyMap());

        assertRefused("A request that read a version runs no other operation after it");
        assertNull(versionSessions.currentVersion());
    }

    @Test
    public void operationOfAnotherRequestCarriesNoVersion() {
        begin("{ jcr(versionAt: 1) { workspace } }", Collections.emptyMap());
        assertEquals(api.selector, versionSessions.currentVersion());

        request = request();
        context = GraphQLContext.newContext().build();
        begin("{ jcr { workspace } }", Collections.emptyMap());

        assertNull(versionSessions.currentVersion());
        versionSessions.checkOperation(context);
    }

    @Test
    public void aVersionThatTheEndOfTheRequestClearedIsNotCarried() {
        begin("{ jcr(versionAt: 1) { workspace } }", Collections.emptyMap());
        assertEquals(api.selector, versionSessions.currentVersion());

        // The end of the request clears the version in core, and no operation starts on the thread after it.
        api.selector = null;

        assertNull(versionSessions.currentVersion());
    }

    @Test
    public void mutationOpensNoVersion() {
        begin("mutation { jcr(versionAt: 1) { workspace } }", Collections.emptyMap());

        assertFalse(versionSessions.isOpened(context));
        assertNull(api.selector);
    }

    @Test
    public void resumeVersionOpensAndClearsTheVersionOfAThread() {
        versionSessions.resumeVersion("at:carried");

        assertEquals("at:carried", api.selector);
        assertEquals("at:carried", versionSessions.currentVersion());

        versionSessions.resumeVersion(null);

        assertNull(api.selector);
        assertNull(versionSessions.currentVersion());
    }

    @Test
    public void isVersionSessionAsksCore() {
        JCRSessionWrapper versionSession = mock(JCRSessionWrapper.class);
        JCRSessionWrapper plainSession = mock(JCRSessionWrapper.class);
        api.versionSessions.add(versionSession);

        assertTrue(versionSessions.isVersionSession(versionSession));
        assertFalse(versionSessions.isVersionSession(plainSession));
        assertFalse(new JcrVersionSessions(null).isVersionSession(versionSession));
    }

    @Test
    public void unsavedValuesOpenTheValuesOfTheFormFromAVariable() throws RepositoryException {
        Map<String, Object> values = new HashMap<>();
        values.put("node", NODE_ID);
        values.put("properties", Arrays.asList(
                property("text", "en", null, "typed", null),
                property("j:counts", "en", GqlJcrPropertyType.LONG, null, Arrays.asList("1", "2"))));
        values.put("propertiesToDelete", Collections.singletonList(deleted("jcr:title", "fr")));
        values.put("mixinsToAdd", Collections.singletonList("jmix:keywords"));
        values.put("mixinsToDelete", Collections.singletonList("jmix:description"));

        begin("query Q($values: InputJCRUnsavedValues) { jcr(unsavedValues: $values) { workspace } }",
                Collections.singletonMap("values", values));

        assertTrue(versionSessions.isOpened(context));
        assertEquals("unsaved:" + NODE_ID, api.selector);
        assertEquals(api.selector, versionSessions.currentVersion());
        assertEquals("core shows unsaved values without a check", 0, api.checks);
        UnsavedValuesRequest unsaved = api.unsavedValues;
        assertEquals(3, unsaved.changes.size());
        assertChange(unsaved.changes.get(0), "text", Locale.ENGLISH, PropertyType.STRING, false, Collections.singletonList("typed"));
        assertChange(unsaved.changes.get(1), "j:counts", Locale.ENGLISH, PropertyType.LONG, true, Arrays.asList("1", "2"));
        assertChange(unsaved.changes.get(2), "jcr:title", Locale.FRENCH, PropertyType.UNDEFINED, false, null);
        assertEquals(Collections.singletonList("jmix:keywords"), unsaved.mixinsToAdd);
        assertEquals(Collections.singletonList("jmix:description"), unsaved.mixinsToDelete);
        assertWritesNothing(api.editSession);
        assertWritesNothing(api.editSession.getNodeByIdentifier(NODE_ID));
        versionSessions.checkOperation(context);
    }

    @Test
    public void unsavedValuesOfANodeThatAnotherUserLocksOpen() throws RepositoryException {
        JCRNodeWrapper formNode = api.editSession.getNodeByIdentifier(NODE_ID);
        when(formNode.isLocked()).thenReturn(true);
        when(formNode.getLockOwner()).thenReturn("another-editor");

        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\", properties: [{name: \"text\", value: \"typed\"}]}) { workspace } }",
                Collections.emptyMap());

        assertTrue(versionSessions.isOpened(context));
        assertEquals("unsaved:" + NODE_ID, api.selector);
        assertWritesNothing(api.editSession);
        assertWritesNothing(formNode);
    }

    @Test
    public void unsavedValuesReadALiteralThatNamesTheNodeByItsPath() {
        begin("{ jcr(unsavedValues: {node: \"/sites/a/text\", properties: [{name: \"count\", type: LONG, value: \"3\"}]}) { workspace } }",
                Collections.emptyMap());

        assertTrue(versionSessions.isOpened(context));
        assertEquals("unsaved:" + NODE_ID, api.selector);
        assertChange(api.unsavedValues.changes.get(0), "count", null, PropertyType.LONG, false, Collections.singletonList("3"));
    }

    @Test
    public void unsavedValuesWithAVersionFail() {
        assertQueryRefused("{ jcr(versionAt: 1000, unsavedValues: {node: \"" + NODE_ID + "\"}) { workspace } }",
                "A query reads unsavedValues without versionAt and without versionOperation");
    }

    @Test
    public void unsavedValuesOfANodeThatDoesNotExistFail() {
        assertQueryRefused("{ jcr(unsavedValues: {node: \"missing\"}) { workspace } }",
                "The node of unsavedValues does not exist: missing");
    }

    @Test
    public void aBinaryUnsavedValueFails() {
        assertQueryRefused("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\", "
                + "properties: [{name: \"data\", type: BINARY, value: \"x\"}]}) { workspace } }",
                "unsavedValues takes no binary value: data");
    }

    @Test
    public void anUnsavedValueThatItsTypeRefusesFails() {
        assertQueryRefused("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\", "
                + "properties: [{name: \"count\", type: LONG, value: \"three\"}]}) { workspace } }",
                "unsavedValues has a value that is not a Long: count");
    }

    @Test
    public void anInternationalizedPropertyWithNoLanguageFails() throws RepositoryException {
        internationalized("jcr:title");

        assertQueryRefused("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\", "
                + "properties: [{name: \"jcr:title\", value: \"typed\"}]}) { workspace } }",
                "unsavedValues has no language for the internationalized property: jcr:title");
    }

    @Test
    public void anInternationalizedPropertyToDeleteWithNoLanguageFails() throws RepositoryException {
        internationalized("jcr:title");

        assertQueryRefused("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\", propertiesToDelete: [{name: \"jcr:title\"}]}) { workspace } }",
                "unsavedValues has no language for the internationalized property: jcr:title");
    }

    @Test
    public void anInternationalizedPropertyOpensInItsLanguage() throws RepositoryException {
        internationalized("jcr:title");

        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\", properties: [{name: \"jcr:title\", language: \"en\", value: \"typed\"}]}) "
                + "{ workspace } }", Collections.emptyMap());

        assertTrue(versionSessions.isOpened(context));
        assertChange(api.unsavedValues.changes.get(0), "jcr:title", Locale.ENGLISH, PropertyType.STRING, false,
                Collections.singletonList("typed"));
    }

    @Test
    public void unsavedValuesInTheLiveWorkspaceFail() {
        begin("{ jcr(workspace: LIVE, unsavedValues: {node: \"" + NODE_ID + "\"}) { workspace } }", Collections.emptyMap());

        assertRefused("A query reads unsaved values in the EDIT workspace only");
    }

    @Test
    public void unsavedValuesOnAJahiaWithoutThemFailAndAVersionStillOpens() {
        api.unsavedValuesSupported = false;

        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\"}) { workspace } }", Collections.emptyMap());

        assertRefused("Reading unsaved values needs the UnsavedValues API of the core, which this Jahia lacks");
        assertNull(api.selector);
        context = GraphQLContext.newContext().build();
        request = request();
        begin("{ jcr(versionAt: 1000) { workspace } }", Collections.emptyMap());
        assertTrue(versionSessions.isOpened(context));
    }

    @Test
    public void aLiteralReadsASingleValueAsAListOfOne() {
        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\", properties: {name: \"j:keywords\", values: \"one\"}, "
                + "mixinsToAdd: \"jmix:keywords\"}) { workspace } }", Collections.emptyMap());

        assertTrue(versionSessions.isOpened(context));
        assertChange(api.unsavedValues.changes.get(0), "j:keywords", null, PropertyType.STRING, true, Collections.singletonList("one"));
        assertEquals(Collections.singletonList("jmix:keywords"), api.unsavedValues.mixinsToAdd);
    }

    @Test
    public void aReferenceTakesTheIdentifierOfItsTarget() {
        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\", properties: [{name: \"r\", type: REFERENCE, value: \"/sites/a/target\"}, "
                + "{name: \"w\", type: WEAKREFERENCE, value: \"/sites/a/target\"}]}) { workspace } }", Collections.emptyMap());

        assertChange(api.unsavedValues.changes.get(0), "r", null, PropertyType.REFERENCE, false, Collections.singletonList(TARGET_ID));
        assertChange(api.unsavedValues.changes.get(1), "w", null, PropertyType.WEAKREFERENCE, false, Collections.singletonList(TARGET_ID));
    }

    @Test
    public void aReferenceToANodeThatDoesNotExistFails() {
        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\", properties: [{name: \"r\", type: REFERENCE, value: \"/sites/a/gone\"}]}) "
                + "{ workspace } }", Collections.emptyMap());

        assertRefused("unsavedValues has a reference to a node that does not exist: r");
    }

    @Test
    public void anEmptyReferenceFails() {
        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\", properties: [{name: \"r\", type: REFERENCE, value: \"\"}]}) { workspace } }",
                Collections.emptyMap());

        assertRefused("unsavedValues has an empty reference: r");
    }

    @Test
    public void aNodeUnderModulesFailsByItsResolvedPath() {
        // The identifier carries no path, so only a check of the node that it resolves to refuses it.
        assertQueryRefused("{ jcr(unsavedValues: {node: \"" + TEMPLATE_ID + "\"}) { workspace } }",
                "unsavedValues shows no node under /modules or /jcr:system: /modules/a/1.0/templates/t");
    }

    @Test
    public void theModulesNodeAndANodeUnderJcrSystemFail() {
        begin("{ jcr(unsavedValues: {node: \"/modules\"}) { workspace } }", Collections.emptyMap());
        assertRefused("unsavedValues shows no node under /modules or /jcr:system: /modules");

        context = GraphQLContext.newContext().build();
        begin("{ jcr(unsavedValues: {node: \"/jcr:system/jcr:versionStorage\"}) { workspace } }", Collections.emptyMap());
        assertRefused("unsavedValues shows no node under /modules or /jcr:system: /jcr:system/jcr:versionStorage");
        assertNull(api.selector);
    }

    @Test
    public void aDateThatTheNotZonedOptionCannotReadFails() {
        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\", properties: [{name: \"d\", option: NOT_ZONED_DATE, value: \"x\"}]}) { workspace } }",
                Collections.emptyMap());

        assertRefused("unsavedValues has a date that the option NOT_ZONED_DATE cannot read, in the format yyyy-MM-dd'T'HH:mm:ss.SSS: d");
    }

    @Test
    public void anEmptyNodeFails() {
        begin("{ jcr(unsavedValues: {node: \"\"}) { workspace } }", Collections.emptyMap());

        assertRefused("unsavedValues names no node");
    }

    @Test
    public void aBinaryPropertyWithNoValueChangesNothing() {
        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\", properties: [{name: \"data\", type: BINARY}]}) { workspace } }",
                Collections.emptyMap());

        assertTrue(versionSessions.isOpened(context));
        assertTrue(api.unsavedValues.changes.isEmpty());
    }

    @Test
    public void tooManyValuesFailBeforeAnyConversion() {
        Map<String, Object> values = new HashMap<>();
        values.put("node", "/sites/a/gone");
        values.put("properties", Collections.singletonList(property("p", null, null, null, strings("x", UnsavedValuesRequest.MAX_ITEMS + 1))));
        begin("query Q($values: InputJCRUnsavedValues) { jcr(unsavedValues: $values) { workspace } }",
                Collections.singletonMap("values", values));

        assertRefused("unsavedValues carries more than " + UnsavedValuesRequest.MAX_ITEMS + " items");
    }

    @Test
    public void propertiesToDeleteAndMixinsCountAsItems() {
        List<Map<String, Object>> deleted = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            Map<String, Object> property = new HashMap<>();
            property.put("name", "p" + i);
            property.put("language", "en");
            deleted.add(property);
        }
        Map<String, Object> values = new HashMap<>();
        values.put("node", "/sites/a/gone");
        values.put("propertiesToDelete", deleted);
        values.put("mixinsToAdd", strings("jmix:a", 400));
        values.put("mixinsToDelete", strings("jmix:d", UnsavedValuesRequest.MAX_ITEMS - 800 + 1));
        begin("query Q($values: InputJCRUnsavedValues) { jcr(unsavedValues: $values) { workspace } }",
                Collections.singletonMap("values", values));

        assertRefused("unsavedValues carries more than " + UnsavedValuesRequest.MAX_ITEMS + " items");
    }

    @Test
    public void asManyValuesAsTheLimitOpen() {
        Map<String, Object> values = new HashMap<>();
        values.put("node", NODE_ID);
        values.put("properties", Collections.singletonList(property("p", null, null, null, strings("x", UnsavedValuesRequest.MAX_ITEMS))));
        begin("query Q($values: InputJCRUnsavedValues) { jcr(unsavedValues: $values) { workspace } }",
                Collections.singletonMap("values", values));

        assertTrue(versionSessions.isOpened(context));
    }

    @Test
    public void aPropertyWithOneValueCountsAsOneItem() {
        List<Map<String, Object>> properties = new ArrayList<>();
        for (int i = 0; i <= UnsavedValuesRequest.MAX_ITEMS; i++) {
            properties.add(property("p" + i, null, null, "x", null));
        }
        Map<String, Object> values = new HashMap<>();
        values.put("node", "/sites/a/gone");
        values.put("properties", properties);
        begin("query Q($values: InputJCRUnsavedValues) { jcr(unsavedValues: $values) { workspace } }",
                Collections.singletonMap("values", values));

        assertRefused("unsavedValues carries more than " + UnsavedValuesRequest.MAX_ITEMS + " items");
    }

    @Test
    public void asManyPropertiesOfOneValueAsTheLimitOpen() {
        List<Map<String, Object>> properties = new ArrayList<>();
        for (int i = 0; i < UnsavedValuesRequest.MAX_ITEMS; i++) {
            properties.add(property("p" + i, null, null, "x", null));
        }
        Map<String, Object> values = new HashMap<>();
        values.put("node", NODE_ID);
        values.put("properties", properties);
        begin("query Q($values: InputJCRUnsavedValues) { jcr(unsavedValues: $values) { workspace } }",
                Collections.singletonMap("values", values));

        assertTrue(versionSessions.isOpened(context));
    }

    @Test
    public void anEmptyPropertyOrPropertyToDeleteFails() {
        for (String list : Arrays.asList("properties", "propertiesToDelete")) {
            Map<String, Object> values = new HashMap<>();
            values.put("node", NODE_ID);
            values.put(list, Collections.singletonList(null));
            begin("query Q($values: InputJCRUnsavedValues) { jcr(unsavedValues: $values) { workspace } }",
                    Collections.singletonMap("values", values));

            assertRefused("unsavedValues has an empty item in " + list);
            assertNull(list, api.selector);
        }
    }

    @Test
    public void aRepositoryFailureOfTheLookupIsNoMissingNode() throws RepositoryException {
        doThrow(new RepositoryException("the mount is down")).when(api.editSession).getNode("/sites/a/mounted");
        begin("{ jcr(unsavedValues: {node: \"/sites/a/mounted\"}) { workspace } }", Collections.emptyMap());

        assertRefused("The unsaved values of this query could not open");
    }

    @Test
    public void asManyPropertiesToDeleteAndMixinsAsTheLimitOpen() {
        List<Map<String, Object>> deleted = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            deleted.add(deleted("p" + i, null));
        }
        Map<String, Object> values = new HashMap<>();
        values.put("node", NODE_ID);
        values.put("propertiesToDelete", deleted);
        values.put("mixinsToAdd", strings("jmix:a", 400));
        values.put("mixinsToDelete", strings("jmix:d", UnsavedValuesRequest.MAX_ITEMS - 800));
        begin("query Q($values: InputJCRUnsavedValues) { jcr(unsavedValues: $values) { workspace } }",
                Collections.singletonMap("values", values));

        assertTrue(versionSessions.isOpened(context));
    }

    @Test
    public void aReferencePathToATemplateFailsByTheRealPath() {
        assertQueryRefused("{ jcr(unsavedValues: {node: \"/sites/a/ref@/t\"}) { workspace } }",
                "unsavedValues shows no node under /modules or /jcr:system: /modules/a/1.0/templates/t");
    }

    @Test
    public void aTranslationNodeFails() {
        assertQueryRefused("{ jcr(unsavedValues: {node: \"/sites/a/text/j:translation_en\"}) { workspace } }",
                "unsavedValues shows no translation node, and the values of a language go to the node: "
                + "/sites/a/text/j:translation_en");
    }

    @Test
    public void aRepositoryFailureOfAReferenceTargetIsNoMissingTarget() throws RepositoryException {
        doThrow(new RepositoryException("the mount is down")).when(api.editSession).getNode("/sites/a/mounted");
        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\", properties: [{name: \"ref\", type: REFERENCE, value: \"/sites/a/mounted\"}]}) "
                + "{ workspace } }", Collections.emptyMap());

        assertRefused("The unsaved values of this query could not open");
    }

    @Test
    public void anEmptyItemInAListFails() {
        Map<String, Object> values = new HashMap<>();
        values.put("node", NODE_ID);
        values.put("mixinsToAdd", Arrays.asList("jmix:a", null));
        begin("query Q($values: InputJCRUnsavedValues) { jcr(unsavedValues: $values) { workspace } }",
                Collections.singletonMap("values", values));

        assertRefused("unsavedValues has an empty item in mixinsToAdd");
        assertNull(api.selector);
    }

    @Test
    public void aChangeThatCoreRefusesFailsWithTheReasonOfCore() {
        api.coreRefusal = "The unsaved values of a form name no mixin of a deployed module: jmix:typo";
        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\", mixinsToAdd: [\"jmix:typo\"]}) { workspace } }",
                Collections.emptyMap());

        assertRefused("unsavedValues is refused: The unsaved values of a form name no mixin of a deployed module: jmix:typo");
        assertNull(api.selector);
    }

    @Test
    public void theBuilderOfCoreGetsTheRemovedMixinsBeforeTheAddedOnes() {
        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\", properties: [{name: \"text\", language: \"en\", value: \"typed\"}],"
                + " propertiesToDelete: [{name: \"old\"}], mixinsToAdd: [\"jmix:a\"], mixinsToDelete: [\"jmix:d\"]}) { workspace } }",
                Collections.emptyMap());

        Object selector = JcrVersionSessions.ReflectiveVersionApi.UnsavedValuesApi
                .load(RecordingSelector.class, RecordingValues.class.getName()).selector(api.unsavedValues);

        assertEquals(Arrays.asList("builder " + api.unsavedValues.nodeIdentifier, "set text en " + PropertyType.STRING + " false [typed]",
                "remove old null", "remove mixin jmix:d", "add mixin jmix:a", "build"), ((RecordingValues) selector).calls);
    }

    @Test
    public void aRefusalOfTheBuilderOfCoreReachesTheCallerAsItIs() {
        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\", mixinsToAdd: [\"jmix:typo\"]}) { workspace } }",
                Collections.emptyMap());
        JcrVersionSessions.ReflectiveVersionApi.UnsavedValuesApi unsavedValuesApi = JcrVersionSessions.ReflectiveVersionApi.UnsavedValuesApi
                .load(RecordingSelector.class, RecordingValues.class.getName());

        try {
            unsavedValuesApi.selector(api.unsavedValues);
            fail("the builder of core refuses the mixin");
        } catch (IllegalArgumentException refusal) {
            assertEquals("no mixin jmix:typo", refusal.getMessage());
        }
    }

    @Test
    public void aCoreWithNoUnsavedValuesClassReadsNoUnsavedValues() {
        assertNull(JcrVersionSessions.ReflectiveVersionApi.UnsavedValuesApi
                .load(RecordingSelector.class, "org.jahia.api.versioning.NoSuchUnsavedValues"));
    }

    @Test
    public void aCoreWhoseUnsavedValuesLackAMethodReadsNoUnsavedValues() {
        assertNull(JcrVersionSessions.ReflectiveVersionApi.UnsavedValuesApi
                .load(RecordingSelector.class, ValuesWithoutBuilder.class.getName()));
    }

    @Test
    public void aCoreWhoseBuilderBuildsAnotherClassReadsNoUnsavedValues() {
        assertNull(JcrVersionSessions.ReflectiveVersionApi.UnsavedValuesApi
                .load(RecordingSelector.class, ValuesOfAnotherBuild.class.getName()));
    }

    /**
     * Stands for the UnsavedValues of core. Its builder records each call in the values it builds, and refuses the mixin
     * {@code jmix:typo}, as core refuses a mixin that no module defines.
     */
    public static final class RecordingValues {
        final List<String> calls;

        private RecordingValues(List<String> calls) {
            this.calls = calls;
        }

        public static Builder builder(String nodeIdentifier) {
            return new Builder(nodeIdentifier);
        }

        public static final class Builder {
            private final List<String> calls = new ArrayList<>();

            private Builder(String nodeIdentifier) {
                calls.add("builder " + nodeIdentifier);
            }

            public Builder setProperty(String name, Locale language, int type, boolean multiple, List<String> values) {
                calls.add("set " + name + " " + language + " " + type + " " + multiple + " " + values);
                return this;
            }

            public Builder removeProperty(String name, Locale language) {
                calls.add("remove " + name + " " + language);
                return this;
            }

            public Builder addMixin(String mixin) {
                refuseAnUnknownMixin(mixin);
                calls.add("add mixin " + mixin);
                return this;
            }

            public Builder removeMixin(String mixin) {
                refuseAnUnknownMixin(mixin);
                calls.add("remove mixin " + mixin);
                return this;
            }

            public RecordingValues build() {
                calls.add("build");
                return new RecordingValues(calls);
            }

            private static void refuseAnUnknownMixin(String mixin) {
                if ("jmix:typo".equals(mixin)) {
                    throw new IllegalArgumentException("no mixin " + mixin);
                }
            }
        }
    }

    /** Stands for the SessionVersionSelector of core, whose selector is the values themselves. */
    public static final class RecordingSelector {
        public static Object withUnsavedValues(RecordingValues values) {
            return values;
        }

        public static Object withUnsavedValues(ValuesOfAnotherBuild values) {
            return values;
        }
    }

    /** Stands for an UnsavedValues of core whose builder builds the values of another class. */
    public static final class ValuesOfAnotherBuild {
        public static RecordingValues.Builder builder(String nodeIdentifier) {
            return RecordingValues.builder(nodeIdentifier);
        }
    }

    /** Stands for an UnsavedValues of core with no builder. */
    public static final class ValuesWithoutBuilder {
    }

    /** As many strings as the count, each the prefix and its index. */
    private static List<String> strings(String prefix, int count) {
        List<String> strings = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            strings.add(prefix + i);
        }
        return strings;
    }

    @Test
    public void unsavedValuesAsAGuestFail() {
        api.user = user("guest");

        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\"}) { workspace } }", Collections.emptyMap());

        assertRefused("A guest cannot read unsaved values");
        assertNull(api.selector);
    }

    @Test
    public void unsavedValuesInsideARenderFail() {
        api.rendering = true;
        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\"}) { workspace } }", Collections.emptyMap());

        assertRefused("A query that runs inside a render cannot read unsaved values");
        assertNull(api.selector);
    }

    @Test
    public void unsavedValuesBesideAnotherRootFieldFail() {
        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\"}) { workspace } currentUser { name } }", Collections.emptyMap());

        assertRefused("A query that reads unsaved values selects the jcr field alone at its root");
    }

    @Test
    public void unsavedValuesWithAVersionOperationFail() {
        begin("{ jcr(versionOperation: \"" + OPERATION_ID + "\", unsavedValues: {node: \"" + NODE_ID + "\"}) { workspace } }",
                Collections.emptyMap());

        assertRefused("A query reads unsavedValues without versionAt and without versionOperation");
        assertEquals("no check of an operation runs", 0, api.checks);
    }

    @Test
    public void anOperationAfterUnsavedValuesInTheSameRequestFails() {
        begin("{ jcr(unsavedValues: {node: \"" + NODE_ID + "\"}) { workspace } }", Collections.emptyMap());
        assertTrue(versionSessions.isOpened(context));

        context = GraphQLContext.newContext().build();
        begin("{ jcr { workspace } }", Collections.emptyMap());

        assertRefused("A request that read unsaved values runs no other operation after it");
    }

    private static Map<String, Object> property(String name, String language, Object type, String value, List<String> values) {
        Map<String, Object> property = new HashMap<>();
        property.put("name", name);
        property.put("language", language);
        property.put("type", type);
        property.put("value", value);
        property.put("values", values);
        return property;
    }

    private static Map<String, Object> deleted(String name, String language) {
        Map<String, Object> property = new HashMap<>();
        property.put("name", name);
        property.put("language", language);
        return property;
    }

    private static void assertChange(UnsavedValuesRequest.PropertyChange change, String name, Locale language, int type,
                                     boolean multiple, List<String> values) {
        assertEquals(name, change.name);
        assertEquals(language, change.language);
        assertEquals(type, change.type);
        assertEquals(multiple, change.multiple);
        assertEquals(values, change.values);
    }

    /**
     * A plain session that knows the node of the form by its identifier and by its path, a reference target by its path,
     * the node /modules, a template under it by its identifier and by its path, and a node under /jcr:system. A value
     * takes its string, a LONG refuses a string that is not digits, and a reference takes the identifier of its target.
     */
    private static JCRSessionWrapper editSession() throws RepositoryException {
        JCRSessionWrapper session = mock(JCRSessionWrapper.class);
        JCRNodeWrapper node = mock(JCRNodeWrapper.class);
        when(node.getIdentifier()).thenReturn(NODE_ID);
        when(node.getPath()).thenReturn("/sites/a/text");
        JCRNodeWrapper template = mock(JCRNodeWrapper.class);
        when(template.getPath()).thenReturn("/modules/a/1.0/templates/t");
        JCRNodeWrapper modules = mock(JCRNodeWrapper.class);
        when(modules.getPath()).thenReturn("/modules");
        JCRNodeWrapper versionStorage = mock(JCRNodeWrapper.class);
        when(versionStorage.getPath()).thenReturn("/jcr:system/jcr:versionStorage");
        JCRNodeWrapper target = mock(JCRNodeWrapper.class);
        when(target.getIdentifier()).thenReturn(TARGET_ID);
        JCRNodeWrapper reference = mock(JCRNodeWrapper.class);
        when(reference.getPath()).thenReturn("/sites/a/ref@/t");
        when(reference.getRealNode()).thenReturn(template);
        JCRNodeWrapper translation = mock(JCRNodeWrapper.class);
        when(translation.getPath()).thenReturn("/sites/a/text/j:translation_en");
        when(translation.isNodeType("jnt:translation")).thenReturn(true);
        for (JCRNodeWrapper real : Arrays.asList(node, template, modules, versionStorage, target, translation)) {
            when(real.getRealNode()).thenReturn(real);
        }
        when(session.getNodeByIdentifier(anyString())).thenThrow(new ItemNotFoundException());
        when(session.getNode(anyString())).thenThrow(new PathNotFoundException());
        doReturn(node).when(session).getNodeByIdentifier(NODE_ID);
        doReturn(node).when(session).getNode("/sites/a/text");
        doReturn(target).when(session).getNode("/sites/a/target");
        doReturn(template).when(session).getNode("/modules/a/1.0/templates/t");
        doReturn(template).when(session).getNodeByIdentifier(TEMPLATE_ID);
        doReturn(reference).when(session).getNode("/sites/a/ref@/t");
        doReturn(translation).when(session).getNode("/sites/a/text/j:translation_en");
        doReturn(modules).when(session).getNode("/modules");
        doReturn(versionStorage).when(session).getNode("/jcr:system/jcr:versionStorage");
        ValueFactory valueFactory = mock(ValueFactory.class);
        when(valueFactory.createValue(anyString(), anyInt())).thenAnswer(invocation -> {
            String string = invocation.getArgument(0);
            if (invocation.<Integer>getArgument(1) == PropertyType.LONG && !string.matches("\\d+")) {
                throw new ValueFormatException("not a long");
            }
            Value value = mock(Value.class);
            when(value.getString()).thenReturn(string);
            return value;
        });
        when(valueFactory.createValue(any(Node.class))).thenAnswer(invocation -> identifierValue(invocation.getArgument(0)));
        when(valueFactory.createValue(any(Node.class), anyBoolean())).thenAnswer(invocation -> identifierValue(invocation.getArgument(0)));
        when(session.getValueFactory()).thenReturn(valueFactory);
        return session;
    }

    /** The value of a reference, whose string is the identifier of its target. */
    private static Value identifierValue(Node target) throws RepositoryException {
        Value value = mock(Value.class);
        String identifier = target.getIdentifier();
        when(value.getString()).thenReturn(identifier);
        return value;
    }

    private void begin(String query, Map<String, Object> variables) {
        Document document = Parser.parse(ParserEnvironment.newParserEnvironment().document(query)
                .parserOptions(ParserOptions.newParserOptions().maxTokens(100000).build()).build());
        OperationDefinition operation = null;
        Map<String, FragmentDefinition> fragments = new HashMap<>();
        for (Definition<?> definition : document.getDefinitions()) {
            if (definition instanceof OperationDefinition) {
                operation = (OperationDefinition) definition;
            } else if (definition instanceof FragmentDefinition) {
                fragments.put(((FragmentDefinition) definition).getName(), (FragmentDefinition) definition);
            }
        }
        versionSessions.beginOperation(operation, fragments, variables, request, context);
    }

    /** Checks that no call on the mock writes, locks or checks out, as the read of unsaved values must not. */
    private static void assertWritesNothing(Object mock) {
        for (Invocation invocation : mockingDetails(mock).getInvocations()) {
            String method = invocation.getMethod().getName();
            assertFalse("The read of unsaved values calls " + method, method.matches(
                    "save|set[A-Z].*|add[A-Z].*|remove|remove[A-Z].*|lock|unlock|checkout|checkin|move|copy|orderBefore|update|merge|restore.*"));
        }
    }

    /** Makes the property of the form node internationalized, as its type defines it. */
    private void internationalized(String name) throws RepositoryException {
        ExtendedPropertyDefinition definition = mock(ExtendedPropertyDefinition.class);
        when(definition.isInternationalized()).thenReturn(true);
        JCRNodeWrapper formNode = api.editSession.getNodeByIdentifier(NODE_ID);
        when(formNode.getApplicablePropertyDefinition(name)).thenReturn(definition);
    }

    /** Runs the query with no variable, and checks that it opens no version and returns the refusal. */
    private void assertQueryRefused(String query, String message) {
        begin(query, Collections.emptyMap());
        assertRefused(message);
        assertNull(api.selector);
    }

    private void assertRefused(String message) {
        assertFalse(versionSessions.isOpened(context));
        try {
            versionSessions.checkOperation(context);
            fail("The operation should be refused");
        } catch (AbortExecutionException e) {
            assertEquals(message, e.getMessage());
        }
    }

    private static HttpServletRequest request() {
        Map<String, Object> attributes = new HashMap<>();
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getAttribute(anyString())).thenAnswer(invocation -> attributes.get(invocation.<String>getArgument(0)));
        doAnswer(invocation -> attributes.put(invocation.getArgument(0), invocation.getArgument(1)))
                .when(request).setAttribute(anyString(), any());
        return request;
    }

    private static JahiaUser user(String name) {
        JahiaUser user = mock(JahiaUser.class);
        when(user.getName()).thenReturn(name);
        when(user.getUsername()).thenReturn(name);
        return user;
    }

    /** A fake of the version sessions of core, which records the version of the thread. */
    private static final class FakeVersionApi implements JcrVersionSessions.VersionApi {

        private final Set<JCRSessionWrapper> versionSessions = new HashSet<>();
        private Object selector;
        private boolean canShow = true;
        private boolean failOnCheck;
        private boolean requested;
        private boolean rendering;
        private int checks;
        private JahiaUser user;
        private boolean unsavedValuesSupported = true;
        private UnsavedValuesRequest unsavedValues;
        private JCRSessionWrapper editSession;
        private String coreRefusal;

        @Override
        public Object atInstant(Instant instant) {
            return "at:" + instant;
        }

        @Override
        public Object atOperation(UUID operationId) {
            return "op:" + operationId;
        }

        @Override
        public boolean supportsUnsavedValues() {
            return unsavedValuesSupported;
        }

        @Override
        public Object withUnsavedValues(UnsavedValuesRequest values) {
            if (coreRefusal != null) {
                throw new IllegalArgumentException(coreRefusal);
            }
            unsavedValues = values;
            return "unsaved:" + values.nodeIdentifier;
        }

        @Override
        public JCRSessionWrapper getEditSession() {
            return editSession;
        }

        @Override
        public void setCurrentVersionSelector(Object selector) {
            this.selector = selector;
        }

        @Override
        public boolean canShowVersion(Object selector) {
            checks++;
            if (failOnCheck) {
                throw new IllegalStateException("core failed");
            }
            return canShow;
        }

        @Override
        public boolean isVersionSessionRequested() {
            // Another caller set a version, or this class did.
            return requested || selector != null;
        }

        @Override
        public boolean isVersionSession(JCRSessionWrapper session) {
            return versionSessions.contains(session);
        }

        @Override
        public boolean isRendering() {
            return rendering;
        }

        @Override
        public JahiaUser getCurrentUser() {
            return user;
        }
    }
}
