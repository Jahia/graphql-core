package org.jahia.modules.graphql.provider.dxm.versioning;

import org.apache.commons.fileupload.FileUploadBase;
import org.jahia.api.Constants;
import org.jahia.modules.graphql.provider.dxm.DataFetchingException;
import org.jahia.modules.graphql.provider.dxm.node.GqlJcrMutationSupport;
import org.jahia.modules.graphql.provider.dxm.node.GqlJcrPropertyOption;
import org.jahia.modules.graphql.provider.dxm.node.GqlJcrPropertyType;
import org.jahia.modules.graphql.provider.dxm.node.GqlJcrWrongInputException;
import org.jahia.services.content.JCRNodeWrapper;
import org.jahia.services.content.JCRSessionWrapper;
import org.jahia.services.content.nodetypes.ExtendedPropertyDefinition;
import org.jahia.utils.LanguageCodeConverters;

import javax.jcr.ItemNotFoundException;
import javax.jcr.PathNotFoundException;
import javax.jcr.PropertyType;
import javax.jcr.RepositoryException;
import javax.jcr.ValueFormatException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The unsaved values of a {@code jcr(unsavedValues:)} argument, read into the strings of their JCR values. The read
 * follows the save of a form: a value takes its type and its option as {@code setPropertiesBatch} takes them, and a
 * reference takes the identifier of its target. A binary value is refused.
 */
final class UnsavedValuesRequest {

    /**
     * The most items that one argument carries. Each value of a property that it sets is one item, and so is a property
     * that it sets with no value, a property that it removes and a mixin that it changes. A value can cost an encryption
     * or a lookup before the query starts.
     */
    static final int MAX_ITEMS = 1000;
    /** A refusal of the argument, whose message the query returns. */
    static final class Refusal extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Refusal(String message) {
            super(message);
        }

        Refusal(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** A property that the form sets, or removes when its values are {@code null}. */
    static final class PropertyChange {
        final String name;
        final Locale language;
        final int type;
        final boolean multiple;
        final List<String> values;

        private PropertyChange(String name, Locale language, int type, boolean multiple, List<String> values) {
            this.name = name;
            this.language = language;
            this.type = type;
            this.multiple = multiple;
            this.values = values;
        }

        static PropertyChange singleValued(String name, Locale language, int type, String value) {
            return new PropertyChange(name, language, type, false, Collections.singletonList(value));
        }

        static PropertyChange multiValued(String name, Locale language, int type, List<String> values) {
            return new PropertyChange(name, language, type, true, Collections.unmodifiableList(new ArrayList<>(values)));
        }

        static PropertyChange removal(String name, Locale language) {
            return new PropertyChange(name, language, PropertyType.UNDEFINED, false, null);
        }
    }

    final String nodeIdentifier;
    final List<PropertyChange> changes;
    final List<String> mixinsToAdd;
    final List<String> mixinsToDelete;

    private UnsavedValuesRequest(String nodeIdentifier, List<PropertyChange> changes, List<String> mixinsToAdd,
                                 List<String> mixinsToDelete) {
        this.nodeIdentifier = nodeIdentifier;
        this.changes = Collections.unmodifiableList(new ArrayList<>(changes));
        this.mixinsToAdd = Collections.unmodifiableList(new ArrayList<>(mixinsToAdd));
        this.mixinsToDelete = Collections.unmodifiableList(new ArrayList<>(mixinsToDelete));
    }

    /**
     * Reads the argument. The sets come before the removals, as the save of a form applies them.
     *
     * @param argument the value of the argument, a map of its fields. A variable gives the map that GraphQL coerces, with
     *                 each enum as its Java constant. A literal of the query gives the map that {@link JcrVersionSessions}
     *                 builds, with each enum as its name and a single value where the schema declares a list.
     * @param session  a plain session of the {@code default} workspace, which resolves the node and the references
     * @return the request
     * @throws Refusal               when the argument names no readable node, the node {@code /modules}, a node under
     *                               it, a node under {@code /jcr:system} or a translation node, carries too many items,
     *                               an empty item or a binary value, carries a value that its type or its option
     *                               refuses, or changes an internationalized property with no language
     * @throws DataFetchingException when the lookup of the node or of the target of a reference fails, and the node is
     *                               not missing
     * @throws RepositoryException   when the repository fails
     */
    static UnsavedValuesRequest read(Map<?, ?> argument, JCRSessionWrapper session) throws RepositoryException {
        Object node = argument.get("node");
        if (node.toString().trim().isEmpty()) {
            throw new Refusal("unsavedValues names no node");
        }
        List<Map<?, ?>> properties = maps("properties", argument.get("properties"));
        List<Map<?, ?>> propertiesToDelete = maps("propertiesToDelete", argument.get("propertiesToDelete"));
        List<String> mixinsToAdd = strings("mixinsToAdd", argument.get("mixinsToAdd"));
        List<String> mixinsToDelete = strings("mixinsToDelete", argument.get("mixinsToDelete"));
        // Counted before any conversion, so that a large argument costs no encryption and no lookup.
        int count = propertiesToDelete.size() + mixinsToAdd.size() + mixinsToDelete.size();
        for (Map<?, ?> property : properties) {
            count += Math.max(1, strings("the values of " + property.get("name"), property.get("values")).size());
        }
        if (count > MAX_ITEMS) {
            throw new Refusal("unsavedValues carries more than " + MAX_ITEMS + " items");
        }
        JCRNodeWrapper formNode = node(session, node.toString());
        // The path of the real node, as core reads it: a reference path such as ref@/t names its target by another path.
        String path = formNode.getRealNode().getPath();
        // Core shows these nodes as they are stored: the templates under /modules feed caches that every user shares.
        if (path.startsWith("/jcr:system") || path.equals("/modules") || path.startsWith("/modules/")) {
            throw new Refusal("unsavedValues shows no node under /modules or /jcr:system: " + path);
        }
        if (formNode.isNodeType(Constants.JAHIANT_TRANSLATION)) {
            throw new Refusal("unsavedValues shows no translation node, and the values of a language go to the node: " + path);
        }
        String nodeIdentifier = formNode.getIdentifier();
        List<PropertyChange> changes = new ArrayList<>();
        for (Map<?, ?> property : properties) {
            PropertyChange change = set(property, formNode, session);
            if (change != null) {
                changes.add(change);
            }
        }
        for (Map<?, ?> property : propertiesToDelete) {
            changes.add(PropertyChange.removal(name(property), language(property, formNode)));
        }
        return new UnsavedValuesRequest(nodeIdentifier, changes, mixinsToAdd, mixinsToDelete);
    }

    /** A node that the user cannot read does not exist for the user, and any other failure of the repository goes on. */
    private static JCRNodeWrapper node(JCRSessionWrapper session, String pathOrId) {
        try {
            return GqlJcrMutationSupport.getNodeFromPathOrId(session, pathOrId);
        } catch (DataFetchingException e) {
            if (!isNotFound(e)) {
                throw e;
            }
            throw new Refusal("The node of unsavedValues does not exist: " + pathOrId);
        }
    }

    /** Core turns each failed lookup of an identifier into an ItemNotFoundException, and warns for a failing provider. */
    private static boolean isNotFound(DataFetchingException e) {
        return e.getCause() instanceof PathNotFoundException || e.getCause() instanceof ItemNotFoundException;
    }

    /** A property with neither a value nor values changes nothing, as for {@code setPropertiesBatch}. */
    private static PropertyChange set(Map<?, ?> property, JCRNodeWrapper formNode, JCRSessionWrapper session)
            throws RepositoryException {
        String name = name(property);
        Object value = property.get("value");
        Object values = property.get("values");
        if (value == null && values == null) {
            return null;
        }
        Locale language = language(property, formNode);
        GqlJcrPropertyType type = enumValue(GqlJcrPropertyType.class, property.get("type"));
        int jcrType = type != null ? type.getValue() : PropertyType.STRING;
        if (jcrType == PropertyType.BINARY) {
            throw new Refusal("unsavedValues takes no binary value: " + name);
        }
        GqlJcrPropertyOption option = enumValue(GqlJcrPropertyOption.class, property.get("option"));
        if (value != null) {
            return PropertyChange.singleValued(name, language, jcrType, convert(name, jcrType, option, value.toString(), session));
        }
        List<String> converted = new ArrayList<>();
        for (String one : strings("the values of " + name, values)) {
            converted.add(convert(name, jcrType, option, one, session));
        }
        return PropertyChange.multiValued(name, language, jcrType, converted);
    }

    // The argument takes each option that a mutation takes, the deprecated NOT_ZONED_DATE included.
    @SuppressWarnings("java:S1874")
    private static String convert(String name, int type, GqlJcrPropertyOption option, String value, JCRSessionWrapper session)
            throws RepositoryException {
        if ((type == PropertyType.REFERENCE || type == PropertyType.WEAKREFERENCE) && value.isEmpty()) {
            throw new Refusal("unsavedValues has an empty reference: " + name);
        }
        try {
            return GqlJcrMutationSupport.getValue(type, option, value, session, null).getString();
        } catch (ValueFormatException e) {
            throw new Refusal("unsavedValues has a value that is not a " + PropertyType.nameFromValue(type) + ": " + name);
        } catch (GqlJcrWrongInputException e) {
            if (option != GqlJcrPropertyOption.NOT_ZONED_DATE) {
                throw e;
            }
            throw new Refusal("unsavedValues has a date that the option NOT_ZONED_DATE cannot read, in the format "
                    + GqlJcrMutationSupport.DEFAULT_DATE_FORMAT + ": " + name);
        } catch (FileUploadBase.FileSizeLimitExceededException | IOException e) {
            // Only a binary value reads a stream, and the read refuses a binary before it converts.
            throw new IllegalStateException(e);
        } catch (DataFetchingException e) {
            if (!isNotFound(e)) {
                throw e;
            }
            // The target of a reference, which the session cannot read.
            throw new Refusal("unsavedValues has a reference to a node that does not exist: " + name);
        }
    }

    private static String name(Map<?, ?> property) {
        return property.get("name").toString();
    }

    /** Core reads an internationalized property in a language only, so a change with no language would show the stored value. */
    private static Locale language(Map<?, ?> property, JCRNodeWrapper formNode) throws RepositoryException {
        Object language = property.get("language");
        if (language != null) {
            return LanguageCodeConverters.languageCodeToLocale(language.toString());
        }
        ExtendedPropertyDefinition definition = formNode.getApplicablePropertyDefinition(name(property));
        if (definition != null && definition.isInternationalized()) {
            throw new Refusal("unsavedValues has no language for the internationalized property: " + name(property));
        }
        return null;
    }

    /** An enum of an input reaches the coerced variables as the Java constant, and a literal as its name. */
    private static <E extends Enum<E>> E enumValue(Class<E> type, Object value) {
        if (value == null) {
            return null;
        }
        return Enum.valueOf(type, value instanceof Enum ? ((Enum<?>) value).name() : value.toString());
    }

    /** A single value where the schema declares a list counts as a list of one, as GraphQL coerces it. */
    private static List<?> list(Object value) {
        if (value == null) {
            return Collections.emptyList();
        }
        return value instanceof Collection ? new ArrayList<>((Collection<?>) value) : Collections.singletonList(value);
    }

    private static List<Map<?, ?>> maps(String list, Object value) {
        List<Map<?, ?>> maps = new ArrayList<>();
        for (Object item : list(value)) {
            if (!(item instanceof Map)) {
                throw new Refusal("unsavedValues has an empty item in " + list);
            }
            maps.add((Map<?, ?>) item);
        }
        return maps;
    }

    private static List<String> strings(String list, Object value) {
        List<String> strings = new ArrayList<>();
        for (Object item : list(value)) {
            if (item == null) {
                throw new Refusal("unsavedValues has an empty item in " + list);
            }
            strings.add(item.toString());
        }
        return strings;
    }
}
