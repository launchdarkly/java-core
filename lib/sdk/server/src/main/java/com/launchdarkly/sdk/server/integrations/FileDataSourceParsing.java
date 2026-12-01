package com.launchdarkly.sdk.server.integrations;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonIOException;
import com.google.gson.JsonSyntaxException;
import com.launchdarkly.sdk.LDValue;
import com.launchdarkly.sdk.ObjectBuilder;
import com.launchdarkly.sdk.server.integrations.FileDataSourceBuilder.SourceInfo;
import com.launchdarkly.sdk.server.subsystems.DataStoreTypes.ItemDescriptor;

import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.reader.ReaderException;
import org.yaml.snakeyaml.reader.UnicodeReader;
import org.yaml.snakeyaml.representer.Representer;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.launchdarkly.sdk.server.DataModel.FEATURES;
import static com.launchdarkly.sdk.server.DataModel.SEGMENTS;

abstract class FileDataSourceParsing {
  private FileDataSourceParsing() {}
  
  /**
   * Indicates that the file processor encountered an error in one of the input files. This exception is
   * not surfaced to the host application, it is only logged, and we don't do anything different programmatically
   * with different kinds of exceptions, therefore it has no subclasses.
   */
  @SuppressWarnings("serial")
  static final class FileDataException extends Exception {
    private final SourceInfo source;
    
    public FileDataException(String message, Throwable cause, SourceInfo source) {
      super(message, cause);
      this.source = source;
    }
  
    public FileDataException(String message, Throwable cause) {
      this(message, cause, null);
    }
  
    public String getDescription() {
      StringBuilder s = new StringBuilder();
      if (getMessage() != null) {
        s.append(getMessage());
      }
      if (getCause() != null) {
        if (s.length() > 0) {
          s.append(" ");
        }
        s.append("[").append(getCause().toString()).append("]");
      }
      if (source != null) {
        s.append(": ").append(source.toString());
      }
      return s.toString();
    }
  }

  /**
   * The basic data structure that we expect all source files to contain. Note that we don't try to
   * parse the flags or segments at this level; that will be done by {@link FlagFactory}.
   */
  static final class FlagFileRep {
    /**
     * What a parser returns for content that holds no document, such as YAML with only a comment or a
     * document marker. It has no entries. The override source compares a result with it by identity,
     * so it must not be modified.
     */
    static final FlagFileRep NO_DOCUMENT = new FlagFileRep();

    Map<String, LDValue> flags;
    Map<String, LDValue> flagValues;
    Map<String, LDValue> segments;
    
    FlagFileRep() {}
  }

  static abstract class FlagFileParser {
    static class JsonParserHolder {
      private static final JsonFlagFileParser INSTANCE = new JsonFlagFileParser();
      static JsonFlagFileParser getInstance() {
        return INSTANCE;
      }
    }
    static class YamlParserHolder {
      private static final YamlFlagFileParser INSTANCE = new YamlFlagFileParser();
      static YamlFlagFileParser getInstance() {
        return INSTANCE;
      }
    }
  
    public abstract FlagFileRep parse(InputStream input) throws FileDataException, IOException;
    
    public static FlagFileParser selectForContent(byte[] data) {
      Reader r = new InputStreamReader(new ByteArrayInputStream(data));
      return detectJson(r) ? JsonParserHolder.getInstance() : YamlParserHolder.getInstance();
    }

    /**
     * Chooses the parser by the extension of the file name: a file whose name ends in {@code .yaml}
     * or {@code .yml}, in any case, is parsed as YAML, and any other file is parsed as JSON. The
     * override source uses this. The file data source keeps choosing by content, with
     * {@link #selectForContent(byte[])}.
     *
     * @param path the file
     * @return the parser for the file
     */
    static FlagFileParser selectForPath(Path path) {
      Path fileName = path.getFileName();
      String name = fileName == null ? "" : fileName.toString().toLowerCase(Locale.ROOT);
      return name.endsWith(".yaml") || name.endsWith(".yml")
          ? YamlParserHolder.getInstance() : JsonParserHolder.getInstance();
    }

    /**
     * Parses the content of a file with the parser that {@link #selectForPath(Path)} chooses. The
     * text encoding is detected from a byte order mark, UTF-8 or UTF-16, and is UTF-8 otherwise, for
     * both formats; the YAML parser does that itself. The override source uses this.
     * The file data source keeps reading JSON in the platform's default encoding.
     *
     * @param path the file
     * @param data its content
     * @return the parsed content
     * @throws FileDataException if the content cannot be decoded or parsed
     * @throws IOException if the content cannot be read
     */
    static FlagFileRep parseForPath(Path path, byte[] data) throws FileDataException, IOException {
      FlagFileParser parser = selectForPath(path);
      if (parser instanceof JsonFlagFileParser) {
        return ((JsonFlagFileParser) parser).parse(new UnicodeReader(new ByteArrayInputStream(data)));
      }
      return parser.parse(new ByteArrayInputStream(data));
    }

    private static boolean detectJson(Reader r) {
      // A valid JSON file for our purposes must be an object, i.e. it must start with '{'
      while (true) {
        try {
          int ch = r.read();
          if (ch < 0) {
            return false;
          }
          if (ch == '{') {
            return true;
          }
          if (!Character.isWhitespace(ch)) {
            return false;
          }
        } catch (IOException e) {
          // COVERAGE: there is no way to simulate this condition in a unit test
          return false;
        }
      }
    }
  }

  static final class JsonFlagFileParser extends FlagFileParser {
    private static final Gson gson = new Gson();

    // Gson ends the message of a syntax error with the position and the JSON path of the error. The
    // path holds the member name that was read last. In a malformed document that can be a value from
    // the file, so the message keeps only the problem and the position.
    private static final Pattern GSON_LOCATION = Pattern.compile("^(.*?) at line (\\d+) column (\\d+) path ");

    // For a malformed Unicode escape, the problem text also holds the four characters of the escape.
    // These characters come from the file, so the message keeps only this start of the problem text.
    private static final String MALFORMED_ESCAPE = "Malformed Unicode escape";
  
    @Override
    public FlagFileRep parse(InputStream input) throws FileDataException, IOException {
      return parse(new InputStreamReader(input));
    }

    /**
     * Parses JSON from text that is already decoded.
     *
     * @param reader the text
     * @return the parsed content
     * @throws FileDataException if the text is not a JSON object, or cannot be decoded
     * @throws IOException if the text cannot be read
     */
    FlagFileRep parse(Reader reader) throws FileDataException, IOException {
      JsonElement tree;
      try {
        tree = gson.fromJson(reader, JsonElement.class);
      } catch (JsonSyntaxException e) {
        throw new FileDataException(describe(e), null);
      } catch (JsonIOException e) {
        // For example, bytes that are not valid in the detected encoding.
        throw new FileDataException("cannot read JSON", e);
      }
      if (tree == null) {
        // Gson finds no value in a file that is empty or white space only, or, since it reads
        // leniently, one that holds only comments. That is not a JSON document. A file that is being
        // rewritten in place can be empty for a moment, and the failure keeps its last good data
        // until it is complete. The failure is logged once, so the message says how to clear the
        // overrides. The file data source never gets here: it parses a file as JSON only when the file
        // starts with '{'.
        throw new FileDataException("the file has no content, which is not a JSON document;"
            + " to remove its overrides, delete the file or write {}", null);
      }
      if (!tree.isJsonObject()) {
        // A document such as null or [] holds no flags. The file data source never gets here either.
        throw new FileDataException("the JSON document is not an object", null);
      }
      return parseJson(tree);
    }
    
    // Describes a syntax error by Gson's problem text and position, without the path. A message in
    // another form gives no detail.
    static String describe(JsonSyntaxException e) {
      Throwable problem = e.getCause() == null ? e : e.getCause();
      Matcher m = GSON_LOCATION.matcher(String.valueOf(problem.getMessage()));
      if (!m.find()) {
        return "cannot parse JSON";
      }
      String text = m.group(1).startsWith(MALFORMED_ESCAPE) ? MALFORMED_ESCAPE : m.group(1);
      return "cannot parse JSON: " + text + " (line " + m.group(2) + ", column " + m.group(3) + ")";
    }

    public FlagFileRep parseJson(JsonElement tree) throws FileDataException, IOException {
      try {
        return gson.fromJson(tree, FlagFileRep.class);
      } catch (JsonSyntaxException e) {
        // COVERAGE: there is no way to simulate this condition in a unit test
        throw new FileDataException("cannot parse JSON", e);
      }    
    }
  }

  /**
   * Parses a FlagFileRep from a YAML file. Two notes about this implementation:
   * <p>
   * 1. We already have logic for parsing (and building) flags using Gson, and would rather not repeat
   * that logic. So, rather than telling SnakeYAML to parse the file directly into a FlagFileRep object -
   * and providing SnakeYAML-specific methods for building flags - we are just parsing the YAML into
   * simple Java objects and then feeding that data into the Gson parser. This is admittedly inefficient,
   * but it also means that we don't have to worry about any differences between how Gson unmarshals an
   * object and how the YAML parser does it. We already know Gson does the right thing for the flag and
   * segment classes, because that's what we use in the SDK.
   * <p>
   * 2. Ideally, it should be possible to have just one parser, since any valid JSON document is supposed
   * to also be parseable as YAML. However, at present, that doesn't work:
   * <ul>
   * <li> SnakeYAML (1.19) rejects many valid JSON documents due to simple things like whitespace.
   * Apparently this is due to supporting only YAML 1.1, not YAML 1.2 which has full JSON support.
   * <li> snakeyaml-engine (https://bitbucket.org/asomov/snakeyaml-engine) says it can handle any JSON,
   * but it's only for Java 8 and above.
   * <li> YamlBeans (https://github.com/EsotericSoftware/yamlbeans) only works right if you're parsing
   * directly into a Java bean instance (which FeatureFlag is not). If you try the "parse to simple
   * Java types (and then feed them into Gson)" approach, it does not correctly parse non-string types
   * (i.e. it treats true as "true"). (https://github.com/EsotericSoftware/yamlbeans/issues/7)
   * </ul>
   */
  static final class YamlFlagFileParser extends FlagFileParser {
    private static final Gson gson = new Gson();
    private static final JsonFlagFileParser jsonFileParser = new JsonFlagFileParser();
    private static final String TAG_MISMATCH =
        "unable to parse YAML: a value cannot be converted to the type that its tag names";
    
    @Override
    public FlagFileRep parse(InputStream input) throws FileDataException, IOException {
      Object root;
      try {
        // A Yaml instance keeps the state of the document that it is loading, so concurrent loads
        // through one instance corrupt each other. Different files can be parsed at the same time,
        // for example by two clients, or by a file data source and an override source, so each parse
        // uses its own instance. SnakeYAML 2 rejects global tags by default, so a document cannot
        // name a class to instantiate (https://github.com/launchdarkly/java-server-sdk/issues/288).
        root = new Yaml().load(input);
      } catch (YAMLException e) {
        // The message of a SnakeYAML exception quotes the lines of the file around the error. Those lines
        // can hold context keys or other data from the file. The failure is logged, and the file data
        // source also reports it in its status. So the message names only the problem and its position,
        // and the SnakeYAML exception is not kept as the cause.
        throw new FileDataException(describe(e), null);
      } catch (IllegalArgumentException | ClassCastException e) {
        // A value with an explicit tag, such as "!!int", that SnakeYAML cannot convert to that type. The
        // exception has no position, and its message can quote the value. Implicit types do not cause it.
        throw new FileDataException(TAG_MISMATCH, null);
      }
      if (root == null) {
        // Empty content, or content with only comments or document markers, holds no document. It has
        // no entries.
        return FlagFileRep.NO_DOCUMENT;
      }
      return jsonFileParser.parseJson(gson.toJsonTree(root));
    }

    private static String describe(YAMLException e) {
      StringBuilder s = new StringBuilder("unable to parse YAML");
      if (e instanceof MarkedYAMLException) {
        MarkedYAMLException m = (MarkedYAMLException) e;
        // SnakeYAML gives the context first, for example "while parsing a flow sequence", and then the
        // problem, for example "expected ',' or ']'".
        appendPart(s, m.getContext(), m.getContextMark());
        appendPart(s, m.getProblem(), m.getProblemMark());
      } else if (e instanceof ReaderException) {
        // The document holds a character that YAML does not allow, such as a control character. The code
        // point identifies the character without the text around it.
        ReaderException r = (ReaderException) e;
        appendPart(s, r.getMessage() + " (code point 0x"
            + Integer.toHexString(r.getCodePoint()).toUpperCase(Locale.ROOT)
            + " at position " + r.getPosition() + ")", null);
      } else if (e.getMessage() != null && e.getMessage().startsWith("Unexpected timestamp")) {
        // A value with the tag "!!timestamp" that is not a timestamp. The message quotes the value.
        return TAG_MISMATCH;
      } else {
        // An error without a position, such as a document that nests too deeply.
        appendPart(s, e.getMessage(), null);
      }
      return s.toString();
    }

    private static void appendPart(StringBuilder s, String text, Mark mark) {
      if (text == null) {
        return;
      }
      s.append(": ").append(text);
      if (mark != null) {
        // A mark counts lines and columns from zero.
        s.append(" (line ").append(mark.getLine() + 1).append(", column ").append(mark.getColumn() + 1).append(")");
      }
    }
  }

  /**
   * Creates flag or segment objects from raw JSON.
   * 
   * Note that the {@code FeatureFlag} and {@code Segment} classes are not public in the Java
   * client, so we refer to those class objects indirectly via {@code VersionedDataKind}; and
   * if we want to construct a flag from scratch, we can't use the constructor but instead must
   * build some JSON and then parse that.
   */
  static abstract class FlagFactory {
    private FlagFactory() {}
    
    static ItemDescriptor flagFromJson(LDValue jsonTree, int version) {
      return FEATURES.deserialize(replaceVersion(jsonTree, version).toJsonString());
    }

    /**
     * Constructs a flag from raw JSON and keeps the version that the document specifies. The
     * override source uses this. The file data source keeps assigning its load version.
     */
    static ItemDescriptor flagFromJson(LDValue jsonTree) {
      return FEATURES.deserialize(jsonTree.toJsonString());
    }

    /**
     * Constructs a flag that always returns the same value. This is done by giving it a single
     * variation and setting the fallthrough variation to that. The file data source passes its
     * load version. The override source passes version zero, because its documents supply no
     * version for a value-only entry.
     */
    static ItemDescriptor flagWithValue(String key, LDValue jsonValue, int version) {
      LDValue o = LDValue.buildObject()
            .put("key", key)
            .put("version", version)
            .put("on", true)
            .put("variations", LDValue.buildArray().add(jsonValue).build())
            .put("fallthrough", LDValue.buildObject().put("variation", 0).build())
            .build();
      // Note that LaunchDarkly normally prevents you from creating a flag with just one variation,
      // but it's the application that validates that; the SDK doesn't care.
      return FEATURES.deserialize(o.toJsonString());
    }
    
    static ItemDescriptor segmentFromJson(LDValue jsonTree, int version) {
      return SEGMENTS.deserialize(replaceVersion(jsonTree, version).toJsonString());
    }

    /**
     * Constructs a segment from raw JSON and keeps the version that the document specifies. The
     * override source uses this.
     */
    static ItemDescriptor segmentFromJson(LDValue jsonTree) {
      return SEGMENTS.deserialize(jsonTree.toJsonString());
    }
    
    private static LDValue replaceVersion(LDValue objectValue, int version) {
      ObjectBuilder b = LDValue.buildObject();
      for (String key: objectValue.keys()) {
        b.put(key, objectValue.get(key));
      }
      b.put("version", version);
      return b.build();
    }
  }
}
