/**
 * Copyright (C) 2009-2017 Simonsoft Nordic AB
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package se.simonsoft.cms.transform.service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.io.StringReader;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import jakarta.inject.Inject;
import javax.xml.transform.stream.StreamSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import se.simonsoft.cms.item.CmsItem;
import se.simonsoft.cms.item.CmsItemId;
import se.simonsoft.cms.item.CmsItemKind;
import se.simonsoft.cms.item.CmsItemLock;
import se.simonsoft.cms.item.CmsItemLockCollection;
import se.simonsoft.cms.item.CmsItemPath;
import se.simonsoft.cms.item.CmsRepository;
import se.simonsoft.cms.item.RepoRevision;
import se.simonsoft.cms.item.commit.CmsCommit;
import se.simonsoft.cms.item.commit.CmsPatchItem;
import se.simonsoft.cms.item.commit.CmsPatchset;
import se.simonsoft.cms.item.commit.FileAdd;
import se.simonsoft.cms.item.commit.FileModificationLocked;
import se.simonsoft.cms.item.commit.FolderExist;
import se.simonsoft.cms.item.config.CmsResourceContext;
import se.simonsoft.cms.item.impl.CmsItemIdArg;
import se.simonsoft.cms.item.info.CmsItemLookup;
import se.simonsoft.cms.item.info.CmsItemNotFoundException;
import se.simonsoft.cms.item.info.CmsRepositoryLookup;
import se.simonsoft.cms.item.naming.CmsItemNameFactory;
import se.simonsoft.cms.item.properties.CmsItemPropertiesMap;
import se.simonsoft.cms.item.structure.CmsItemClassificationXml;
import se.simonsoft.cms.reporting.CmsItemLookupReporting;
import se.simonsoft.cms.transform.config.databind.TransformConfig;
import se.simonsoft.cms.transform.config.databind.TransformImportOptions;
import se.simonsoft.cms.transform.lookup.CmsItemLookupTransform;
import se.simonsoft.cms.transform.schema.TransformSchemaService;
import se.simonsoft.cms.transform.schema.TransformSchemaValidationException;
import se.simonsoft.cms.xmlsource.handler.s9api.XmlSourceDocumentS9api;
import se.simonsoft.cms.xmlsource.handler.s9api.XmlSourceReaderS9api;
import se.simonsoft.cms.xmlsource.transform.SaxonOutputURIResolverXdm;
import se.simonsoft.cms.xmlsource.transform.TransformOptions;
import se.simonsoft.cms.xmlsource.transform.TransformStreamProvider;
import se.simonsoft.cms.xmlsource.transform.TransformerService;
import se.simonsoft.cms.xmlsource.transform.TransformerServiceFactory;

public class TransformServiceXsl implements TransformService {
	
	private final CmsCommit commit;
	private final CmsItemLookup itemLookup;
	private final CmsItemLookupReporting itemLookupReporting;
	private final CmsItemLookup itemLookupTransform;
	private final TransformerServiceFactory transformerServiceFactory;
	private final CmsRepositoryLookup repoLookup;
	private final XmlSourceReaderS9api sourceReader;
	private final CmsItemNameFactory itemNameFactory;
	private final TransformSchemaService schemaService;
	
	private final TransformerService transformerOutput;
	
	private static final String TRANSFORM_LOCK_COMMENT = "Locked for transform";
	private static final String TRANSFORM_BASE_PROP_KEY = "abx:TransformBase";
	private static final String TRANSFORM_NAME_PROP_KEY = "abx:TransformName";
	private static final int HISTORY_MSG_MAX_SIZE = 2000;
	private static final String OUTPUT_TRANSFORM = "se/simonsoft/cms/transform/output.xsl";

	// Schema validation params, CamelCase keys are not forwarded to the XSL.
	private static final String PARAM_SCHEMA_VALIDATE = "SchemaValidate";
	// Same name as the config option used by release and Fonto (ReleaseConfiguration in cms-release).
	private static final String PARAM_SCHEMA_QUALIFIED_NAME = "SchemaQualifiedName";
	private static final String PARAM_SCHEMA_VARIANT = "SchemaVariant";
	// Transform and validate without locking or committing, fail if items that would be modified are locked.
	// Lowercase like the AWS CLI --dryrun, so also forwarded to the XSL like the other lowercase params.
	private static final String PARAM_DRYRUN = "dryrun";
	// CMS-2028 Folder transform: "immediates" (default) transforms each immediate file, "list" transforms a listing
	// of the folder once (the XSL can access each item via cmsfn functions or doc()). Not yet: "recursive" (as svn).
	private static final String PARAM_DIR = "dir";
	static final String DIR_IMMEDIATES = "immediates";
	static final String DIR_LIST = "list";

	private static final int HTTP_URL_CONNECTION_READ_TIMEOUT = 60000;  	// 60 seconds
	private static final int HTTP_URL_CONNECTION_CONNECT_TIMEOUT = 30000;  	// 30 seconds
	private static final String HTTP_URL_CONNECTION_USER_AGENT = "cms-transform/1.0";

	private static final Logger logger = LoggerFactory.getLogger(TransformServiceXsl.class);

	@Inject
	public TransformServiceXsl(
			CmsCommit commit,
			CmsItemLookup itemLookup,
			CmsItemLookupReporting itemLookupReporting,
			CmsRepositoryLookup lookupRepo,
			TransformerServiceFactory transfromerServiceFactory,
			XmlSourceReaderS9api sourceReader,
			CmsItemNameFactory itemNameFactory,
			TransformSchemaService schemaService
			) {
		
		this.commit = commit;
		this.itemLookup = itemLookup;
		this.itemLookupReporting = itemLookupReporting;
		this.repoLookup = lookupRepo;
		this.transformerServiceFactory = transfromerServiceFactory;
		this.sourceReader = sourceReader;
		this.itemNameFactory = itemNameFactory;
		this.schemaService = schemaService;
		
		this.transformerOutput = transfromerServiceFactory.buildTransformerService(new StreamSource(this.getClass().getClassLoader().getResourceAsStream(OUTPUT_TRANSFORM)));
		this.itemLookupTransform = new CmsItemLookupTransform(itemLookup, itemLookupReporting);
	}

	@Override
	public TransformResult transform(CmsItemId itemId, TransformConfig config) {
		if (config == null || config.getOptions() == null) {
			throw new IllegalArgumentException("TransformServiceXsl needs a valid TransformConfig object.");
		}
		
		final CmsItemId baseItemId = itemId;
		final CmsRepository repository = baseItemId.getRepository();
		final RepoRevision baseRevision = repoLookup.getYoungest(repository);
		
		// Prevent repository root, could be supported but requires some refactoring below.
		if (baseItemId.getRelPath() == null) {
			throw new IllegalArgumentException("TransformServiceXsl does not support repository root.");
		}
		
		if (!config.getOptions().getType().equals("xsl")) {
			throw new IllegalArgumentException("TransformServiceXsl can only handle xsl transforms but was given: " + config.getOptions().getType());
		}
		
		final String stylesheet = config.getOptions().getParams().get("stylesheet");
		if (stylesheet == null || stylesheet.trim().isEmpty()) {
			throw new IllegalArgumentException("Requires a valid stylesheet path or stylesheet name.");
		}
		
		final CmsItemPath outputPath = getOutputPath(baseItemId ,config.getOptions().getParams().get("output"));
		if (!pathExists(repository, outputPath)) {
			throw new IllegalArgumentException("Specified output must be an existing folder: " + outputPath.getPath());
		}
		
		final TransformSchemaValidation schemaValidation = getSchemaValidation(config.getOptions().getParams(), baseItemId);
		final boolean dryRun = Boolean.parseBoolean(config.getOptions().getParams().get(PARAM_DRYRUN));
		final TransformResult result = new TransformResult(dryRun, baseRevision);
		if (dryRun) {
			logger.info("Transform dry run, nothing will be locked or committed: {}", baseItemId);
		}
		
		CmsItem item = itemLookup.getItem(baseItemId);
		
		final TransformerService transformerService = getTransformerService(baseItemId, stylesheet);
		
		// CmsItemLookupTransform will capture items with specific class, normal items will resolve via normal CmsItemLookup.
		transformerService.setItemLookup(itemLookupTransform);
		
		final CmsPatchset patchset = new CmsPatchset(repository, baseRevision);
		TransformOptions transformOptions = new TransformOptions();
		// Custom parameters, same convention as ReleaseExportOptions: a params entry whose key is all
		// lowercase (optionally with digits/hyphens) is forwarded to the XSL transform as a stylesheet
		// parameter. Setting a parameter that is not declared in the stylesheet does not trigger failure
		// (Saxon 9.7), so this can forward unconditionally without excluding the well-known keys above.
		for (Map.Entry<String, String> e : config.getOptions().getParams().entrySet()) {
			if (e.getKey().matches("^[a-z][a-z0-9-]{1,100}")) {
				transformOptions.setParameter(e.getKey(), e.getValue());
			}
		}

		final String dir = getParamOptional(config.getOptions().getParams(), PARAM_DIR).orElse(DIR_IMMEDIATES);
		if (!DIR_IMMEDIATES.equals(dir) && !DIR_LIST.equals(dir)) {
			throw new IllegalArgumentException("Param '" + PARAM_DIR + "' must be '" + DIR_IMMEDIATES + "' or '" + DIR_LIST + "': " + dir);
		}

		if (DIR_LIST.equals(dir) && item.getKind() != CmsItemKind.Folder) {
			throw new IllegalArgumentException("Param '" + PARAM_DIR + "' " + DIR_LIST + " requires a folder: " + baseItemId);
		}
		if (DIR_LIST.equals(dir) && outputPath != null) {
			throw new IllegalArgumentException("Param '" + PARAM_DIR + "' " + DIR_LIST + " requires param 'output' set to empty string, only result-documents are committed.");
		}

		Set<CmsItemId> items = new LinkedHashSet<>();
		String listing = null;
		if (item.getKind() == CmsItemKind.Folder) {
			Set<CmsItemId> files = itemLookup.getImmediateFiles(baseItemId);
			// Filtering based on CmsItemClassificationXml in combination with tikahtml cms:class.
			// Workaround for backend returning itemIds with p=-1, remove when fixed in backend. 
			// Never transforms non-head anyway.
			files.stream().filter(fileId -> isTransformable(fileId)).forEach(fileId -> items.add(fileId.withPegRev(null)));
			logger.info("Transform proceeding with {} of {} items in folder: {}", items.size(), files.size(), baseItemId);
			if (DIR_LIST.equals(dir)) {
				// CMS-2028 A single transform of a listing of the folder, instead of each item.
				listing = getListing(baseItemId, files, items);
				items.clear();
			}
		} else {
			items.add(baseItemId);
		}
		
		// Locked items can be any items in the repository (any number), not just the input items.
		final Set<CmsItemLock> locked = new HashSet<>();
		try {
			if (listing != null) {
				locked.addAll(transformListing(baseItemId, listing, config, transformerService, transformOptions, patchset, schemaValidation, result));
			}
			for (CmsItemId id: items) {
				locked.addAll(transformItem(id, config, transformerService, transformOptions, patchset, schemaValidation, result));
			}
		} catch (RuntimeException e) {
			logger.warn("Failed to transform / lock items: {}", e.getMessage(), e);
			// Release all locks taken by previous iterations of the loop.
			unlockItemsFailure(locked);
			throw e;
		}
		
		if (schemaValidation != null) {
			try {
				schemaValidation.complete();
			} catch (TransformSchemaValidationException e) {
				// Nothing is committed if any item fails validation.
				unlockItemsFailure(locked);
				// The dry run also reports the locks, the validation issues have priority.
				throw dryRun ? new TransformDryRunException(e, result.getLocked()) : e;
			} catch (RuntimeException e) {
				unlockItemsFailure(locked);
				throw e;
			}
		}
		
		List<String> messages = transformOptions.getMessageListener().getMessages();
		String completeMessage = getCompleteMessageString(config.getOptions().getParams().get("comment"), messages);
		if (completeMessage != null && !completeMessage.trim().isEmpty()) {
			patchset.setHistoryMessage(completeMessage);
		}

		applyRevisionProperties(patchset, config.getOptions().getRevprops());

		if (dryRun) {
			if (!result.getLocked().isEmpty()) {
				// The transform would fail when locking these items.
				logger.warn("Dry run failed, items are locked (base revision {}): {}", baseRevision.getNumber(), result.getLocked().keySet());
				throw new TransformDryRunException(null, result.getLocked());
			}
			logger.info("{} (base revision {})", result.getMessage(), baseRevision.getNumber());
			return result;
		}

		RepoRevision r = commit.run(patchset);
		result.setRevision(r);
		logger.debug("Transform complete, commited with rev: {}", r.getNumber());
		return result;
	}

	@Override
	public CmsItem importItemValidate(CmsItemId itemId, TransformImportOptions config) {
		final CmsRepository repository = itemId.getRepository();
		
		final boolean overwrite = Boolean.parseBoolean(config.getParams().get("overwrite"));
		if (overwrite) {
			throw new IllegalArgumentException("The overwrite option is currently not supported.");
		}

		final String pathext = config.getParams().get("pathext");
		if (pathext == null || pathext.isEmpty()) {
			throw new IllegalArgumentException("No pathext parameter was supplied.");
		}
		
		final CmsItem location;
		try {
			location = itemLookup.getItem(repository.getItemId(itemId.getRelPath(), null));
			if (!location.getKind().isFolder()) {
				throw new IllegalArgumentException("Item must be an existing folder: " + itemId);
			}
		} catch (CmsItemNotFoundException e) {
			throw new IllegalArgumentException("Item must be an existing folder: " + itemId, e);
		}
		
		final String pathnamebase = config.getParams().get("pathnamebase");
		final boolean hasPathnamebase = pathnamebase != null && !pathnamebase.isEmpty();

		final boolean isShardParent = CmsItemNameFactory.isShardParent(location);
		
		if (isShardParent) {
			if (hasPathnamebase) throw new IllegalArgumentException("The 'pathnamebase' is not allowed when the folder is a shardparent with a name pattern.");
		} else if (hasPathnamebase) {
			// This is fine, keeping same logic as in importItem.
		} else {
			throw new IllegalArgumentException("Either the folder must be a shardparent with a name pattern or a 'pathnamebase' parameter must be supplied.");
		}
		
		return location;
	}
	
	@Override
	public Set<CmsItemId> importItem(CmsItemId itemId, TransformImportOptions config) {
		Set<CmsItemId> response = new HashSet<>();

		if (config == null) {
			throw new IllegalArgumentException("Import requires a valid TransformImportOptions object.");
		}

		final String url = config.getUrl();
		final String content = config.getContent();
		final CmsRepository repository = itemId.getRepository();
		final RepoRevision baseRevision = repoLookup.getYoungest(repository);
		final CmsPatchset patchset = new CmsPatchset(repository, baseRevision);
		final CmsItemPropertiesMap properties = config.getItemPropertiesMap();


		final CmsItem location = importItemValidate(itemId, config);
		CmsItemPath relPath = itemId.getRelPath();
		final boolean overwrite = Boolean.parseBoolean(config.getParams().get("overwrite"));

		final String pathnamebase = config.getParams().get("pathnamebase");
		final boolean hasPathnamebase = pathnamebase != null && !pathnamebase.isEmpty();

		final boolean isShardParent = CmsItemNameFactory.isShardParent(location);
		final TransformSchemaValidation schemaValidation = getSchemaValidation(config.getParams(), itemId);

		if (isShardParent) {
			if (hasPathnamebase) throw new IllegalArgumentException("The 'pathnamebase' is not allowed when the folder is a shardparent with a name pattern.");
			relPath = this.itemNameFactory.getItemPath(location, config.getParams().get("pathext"));
		} else if (hasPathnamebase) {
			relPath = relPath.append(String.format("%s.%s", pathnamebase, config.getParams().get("pathext")));
		} else {
			throw new IllegalArgumentException("Either the folder must be a shardparent with a name pattern or a 'pathnamebase' parameter must be supplied.");
		}

		final Set<CmsItemLock> locked = new HashSet<>();
		try {
			InputStream stream;
			if (url != null && !url.trim().isEmpty()) {
				// The file content is to be downloaded from the provided URL
				stream = download(url);
			} else if (content != null && !content.isEmpty()) {
				// The file contents are already provided
				stream = new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
			} else {
				throw new IllegalArgumentException("Import requires either a valid URL or content.");
			}
			stream = validateSchema(schemaValidation, relPath, stream);
			if (schemaValidation != null) schemaValidation.complete();
			CmsItemLock lock = addToPatchset(patchset, relPath, stream, overwrite, properties, new TransformResult(false, baseRevision));
			if (lock != null) locked.add(lock);
			String comment = config.getParams().get("comment");
			if (comment != null && !comment.trim().isEmpty()) patchset.setHistoryMessage(comment);
			RepoRevision r = commit.run(patchset);
			if (url != null && !url.trim().isEmpty()) {
				logger.info("Import URL complete: {} -> {}, committed with rev: {}", url, relPath, r.getNumber());
			} else {
				logger.info("Importing content complete: {}, committed with rev: {}", relPath, r.getNumber());
			}
			response.add(new CmsItemIdArg(repository, relPath).withPegRev(r.getNumber()));
		} catch (IOException | URISyntaxException | InterruptedException e) {
			logger.error("Failed to download content from URL: {}", url, e);
			unlockItemsFailure(locked);
			throw new RuntimeException("Failed to download content from URL: " + url, e);
		} catch (RuntimeException e) {
			logger.warn("Failed to import item: {}", e.getMessage(), e);
			unlockItemsFailure(locked);
			throw e;
		}

		return response;
	}

	private InputStream download(String url) throws IOException, URISyntaxException, InterruptedException {
		HttpClient client = HttpClient.newBuilder()
				.connectTimeout(Duration.ofMillis(HTTP_URL_CONNECTION_CONNECT_TIMEOUT))
				.followRedirects(HttpClient.Redirect.NORMAL)
				.build();

		HttpRequest request = HttpRequest.newBuilder()
				.uri(URI.create(url))
				.timeout(Duration.ofMillis(HTTP_URL_CONNECTION_READ_TIMEOUT))
		// Use the default User-Agent for now. Consider injecting a good universal value in CMS 6.0.
		//		.header("User-Agent", HTTP_URL_CONNECTION_USER_AGENT)
				.GET()
				.build();

		HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());

		if (response.statusCode() == 200) {
			return response.body();
		} else {
			throw new IOException("HTTP request failed with response code: " + response.statusCode() + " for URL: " + url);
		}
	}


	private boolean isTransformable(CmsItemId itemId) {
		
		CmsItemClassificationXml classification = new CmsItemClassificationXml();
		if (classification.isXml(itemId)) {
			return true;
		}
		CmsItem item = this.itemLookup.getItem(itemId);
		return item.isCmsClass("tikahtml");
    }
	
	private Set<CmsItemLock> transformItem(CmsItemId baseItemId, TransformConfig config, TransformerService transformerService, TransformOptions transformOptions, CmsPatchset patchset, TransformSchemaValidation schemaValidation, TransformResult result) {
		
		logger.debug("Transforming itemid: {}", baseItemId);
		final CmsItemPropertiesMap props = getProperties(baseItemId, config);
		// Output path can be null if explicitly set to empty string.
		final CmsItemPath outputPath = getOutputPath(baseItemId, config.getOptions().getParams().get("output"));
		final boolean overwrite = Boolean.valueOf(config.getOptions().getParams().get("overwrite"));
		final Set<CmsItemLock> locked = new HashSet<>();
		
		SaxonOutputURIResolverXdm outputURIResolver = new SaxonOutputURIResolverXdm(sourceReader);
		transformOptions.setOutputURIResolver(outputURIResolver);
		
		try {
			
			TransformStreamProvider baseStreamProvider = transformerService.getTransformStreamProvider(baseItemId, transformOptions);
			// Detects empty stream and aborts them via EmptyStreamException, which is caught and logged as warning.
			// Assume only non-principal output if the output path is explicitly set to repo root.
			if (outputPath != null) {
				CmsItemPath path = outputPath.append(baseItemId.getRelPath().getName());
				CmsItemLock lock = addToPatchset(patchset, path, validateSchema(schemaValidation, path, baseStreamProvider.get()), overwrite, props, result);
				if (lock != null) locked.add(lock); // Added items are not locked.
			} else {
				// Discard the principal output.
				baseStreamProvider.get();
			}
			
			Set<String> resultDocsHrefs = outputURIResolver.getResultDocumentHrefs();
			for (String href: resultDocsHrefs) {
				if (href.startsWith("/") && outputPath != null) {
					throw new IllegalArgumentException("Relative href must not start with slash: " + href);
				}
				String decodedHref = decodeHref(href); // Items will be commited with decoded hrefs.
				CmsItemPath path;
				if (outputPath != null) {
					path = outputPath.append(Arrays.asList(decodedHref.split("/")));
				} else {
					try {
						path = new CmsItemPath(decodedHref);
					} catch (IllegalArgumentException e) {
						throw new IllegalArgumentException("The href must be a valid CmsItemPath when output path is configured to repository root: " + decodedHref, e);
					}
				}
				
				InputStream stream = getResultDocumentStream(outputURIResolver, href, path, schemaValidation);
				if (stream == null) {
					continue;
				}
				CmsItemLock lock = addToPatchset(patchset, path, stream, overwrite, props, result);
				if (lock != null) locked.add(lock);
			}
		} catch (RuntimeException e) {
			// Unlock locks taken in this invocation of transformItem.
			unlockItemsFailure(locked);
			throw e;
		}
		return locked;
	}
	
	/**
	 * CMS-2028 A single transform of a listing of a folder (param dir=list), see {@link #getListing(CmsItemId, Set, Set)}.
	 * Only result-documents are committed, the output param is empty string (hrefs relative to the repository root).
	 */
	private Set<CmsItemLock> transformListing(CmsItemId folderId, String listing, TransformConfig config, TransformerService transformerService, TransformOptions transformOptions, CmsPatchset patchset, TransformSchemaValidation schemaValidation, TransformResult result) {

		logger.debug("Transforming listing of folder: {}", folderId);
		final CmsItemPropertiesMap props = getProperties(folderId, config);
		final boolean overwrite = Boolean.valueOf(config.getOptions().getParams().get("overwrite"));
		final Set<CmsItemLock> locked = new HashSet<>();

		SaxonOutputURIResolverXdm outputURIResolver = new SaxonOutputURIResolverXdm(sourceReader);
		transformOptions.setOutputURIResolver(outputURIResolver);

		try {
			// Discard the principal output.
			transformerService.getTransformStreamProvider(new StringReader(listing), transformOptions).get();

			for (String href: outputURIResolver.getResultDocumentHrefs()) {
				String decodedHref = decodeHref(href); // Items will be commited with decoded hrefs.
				CmsItemPath path;
				try {
					path = new CmsItemPath(decodedHref);
				} catch (IllegalArgumentException e) {
					throw new IllegalArgumentException("The href must be a valid CmsItemPath when output path is configured to repository root: " + decodedHref, e);
				}
				InputStream stream = getResultDocumentStream(outputURIResolver, href, path, schemaValidation);
				if (stream == null) {
					continue;
				}
				CmsItemLock lock = addToPatchset(patchset, path, stream, overwrite, props, result);
				if (lock != null) locked.add(lock);
			}
		} catch (RuntimeException e) {
			// Unlock locks taken in this invocation of transformListing.
			unlockItemsFailure(locked);
			throw e;
		}
		return locked;
	}

	/**
	 * @return the result-document after the output transform and schema validation, or a text result-document as is,
	 * null if it should be discarded
	 */
	private InputStream getResultDocumentStream(SaxonOutputURIResolverXdm outputURIResolver, String href, CmsItemPath path, TransformSchemaValidation schemaValidation) {
		XmlSourceDocumentS9api resultDocument = outputURIResolver.getResultDocument(href);
		if (resultDocument != null) {
			TransformStreamProvider streamProvider = transformerOutput.getTransformStreamProvider(resultDocument, null);
			return validateSchema(schemaValidation, path, streamProvider.get());
		}
		// CMS-2028 Text result-document (method="text"), e.g. a script generated by the transform.
		// Not processed by the output transform and never schema validated.
		InputStream text = outputURIResolver.getResultTextInputStream(href);
		if (text == null) {
			logger.warn("Transform of item at path: '{}' resulted in a document without root element, will be discarded.", path);
		}
		return text;
	}

	/**
	 * CMS-2028 Listing of the immediate files in a folder, the source of a transform with param dir=list.
	 * Inspired by 'svn list --xml', each entry with cms:logicalid and cms:transformable (transformed with dir=immediates).
	 *
	 * TODO: After the migration to Quarkus, serialize with Jackson (jackson-dataformat-xml XmlMapper) instead of
	 * building the string, using classes matching the 'svn list --xml' format (lists/list/entry), the reverse of
	 * SvnDatasetLoader in quarkus-svn-extension. Bind the "cms" prefix on the XMLStreamWriter (otherwise Woodstox
	 * generates prefixes). The XSL would then match /lists/list, prepared for dir=recursive (same as the svn cli).
	 */
	String getListing(CmsItemId folderId, Set<CmsItemId> files, Set<CmsItemId> transformable) {
		TreeMap<String, CmsItemId> sorted = new TreeMap<>();
		for (CmsItemId fileId : files) {
			CmsItemId id = fileId.withPegRev(null);
			sorted.put(id.getRelPath().getName(), id);
		}
		StringBuilder sb = new StringBuilder();
		sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
		sb.append("<list xmlns:cms=\"http://www.simonsoft.se/namespace/cms\"");
		sb.append(" path=\"").append(escapeXml(folderId.getRelPath().getPath())).append('"');
		sb.append(" cms:logicalid=\"").append(escapeXml(folderId.withPegRev(null).getLogicalId())).append("\">\n");
		for (Map.Entry<String, CmsItemId> e : sorted.entrySet()) {
			sb.append("<entry kind=\"file\"");
			sb.append(" cms:logicalid=\"").append(escapeXml(e.getValue().getLogicalId())).append('"');
			sb.append(" cms:transformable=\"").append(transformable.contains(e.getValue())).append("\">");
			sb.append("<name>").append(escapeXml(e.getKey())).append("</name>");
			sb.append("</entry>\n");
		}
		sb.append("</list>\n");
		return sb.toString();
	}

	private static String escapeXml(String s) {
		return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
	}

	private void unlockItemsFailure(Set<CmsItemLock> locked) {
		logger.info("Transform failed, unlocking {} items.", locked.size());
		try {
			this.commit.unlock(locked.toArray(new CmsItemLock[0]));
		} catch (Exception e) {
			logger.warn("Failed to unlock items after transform / locking failed: {}", e.getMessage(), e);
		}
	}
	
	private String getCompleteMessageString(String comment, List<String> messages) {
		StringBuilder sb = new StringBuilder();
		sb.append(comment);
		
		if (!messages.isEmpty()) {
			sb.append("\n");
		}
		
		Iterator<String> iterator = messages.iterator();
		boolean addMoreMessages = iterator.hasNext();
		while (addMoreMessages) {
			String message = iterator.next();
			if (message != null && !message.trim().isEmpty()) {
				if ((sb.length() + message.length()) < HISTORY_MSG_MAX_SIZE) {
					sb.append("\n");
					sb.append(message);
					addMoreMessages = iterator.hasNext();
				} else {
					logger.info("Max history message size ({}) reached truncating", HISTORY_MSG_MAX_SIZE);
					sb.append("\n");
					sb.append("...");
					addMoreMessages = false;
				}
			}
		}
		return sb.toString();
	}


	/**
	 * Applies configured SVN revision properties to the patchset.
	 * Keys must follow the codebase's 'prefix:name' convention (e.g. abx:TransformBase, cms:rid).
	 */
	void applyRevisionProperties(CmsPatchset patchset, Map<String, String> revprops) {
		if (revprops == null || revprops.isEmpty()) {
			return;
		}
		for (String key : revprops.keySet()) {
			validateRevpropKey(key);
		}
		for (Map.Entry<String, String> entry : revprops.entrySet()) {
			patchset.setRevisionProperty(entry.getKey(), entry.getValue());
		}
	}

	void validateRevpropKey(String key) {
		String[] parts = key == null ? new String[0] : key.split(":", -1);
		if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
			throw new IllegalArgumentException(
					"Invalid revprop key: '" + key + "'. Must have the form 'prefix:name' (exactly one colon), e.g. 'cms:Move'.");
		}
	}

	/**
	 * @param result records the item, in a dry run the item is not locked, existing locks are recorded instead
	 * @return the lock taken, null if none
	 */
	private CmsItemLock addToPatchset(CmsPatchset patchset, CmsItemPath relPath, InputStream stream, boolean overwrite, CmsItemPropertiesMap properties, TransformResult result) {
		CmsItemLock lock = null;
		try {
			final InputStream inputStream = getInputStreamNotEmpty(stream);
			boolean pathExists = pathExists(patchset.getRepository(), relPath);
			if (!pathExists) {
				addFolderExists(patchset, relPath.getParent());
				logger.debug("No file at path: '{}' will add new file.", relPath);
				FileAdd fileAdd = new FileAdd(relPath, inputStream);
				fileAdd.setPropertyChange(properties);
				patchset.add(fileAdd);
				result.addAdded(relPath);
			} else if (overwrite && result.isDryRun()) {
				CmsItemId itemId = patchset.getRepository().getItemId().withRelPath(relPath);
				CmsItemLock existing = itemLookup.getLocked(itemId);
				if (existing != null) {
					logger.warn("Dry run, existing file at path '{}' is locked by '{}' (comment: '{}'), the dry run will fail.", relPath.getPath(), existing.getOwner(), existing.getComment());
					result.addLocked(relPath, existing);
				} else {
					logger.debug("Dry run, existing file at path '{}' would be modified.", relPath.getPath());
				}
				result.addModified(relPath);
			} else if (overwrite) {
				logger.debug("Overwrite is allowed, existing file at path '{}' will be modified.", relPath.getPath());
				CmsItemId itemId = patchset.getRepository().getItemId().withRelPath(relPath);
				CmsItemLockCollection locks = commit.lock(TRANSFORM_LOCK_COMMENT, patchset.getBaseRevision(), itemId.getRelPath());
				if (locks != null && locks.getSingle() == null) {
					throw new IllegalStateException("Unable to retrieve the lock token after locking " + itemId);
				}
				lock = locks.getSingle();
				patchset.addLock(lock);
				FileModificationLocked fileMod = new FileModificationLocked(relPath, inputStream);
				fileMod.setPropertyChange(properties);
				patchset.add(fileMod);
				result.addModified(relPath);
			} else {
				throw new IllegalStateException("Item already exists, config prohibiting overwrite of existing items: " + relPath);
			}
		} catch (IOException e) {
			throw new RuntimeException("Failed to read stream from transform.", e);
		} catch (EmptyStreamException e) {
			logger.warn("Transform of item at path: '{}'  resulted in empty document, will be discarded.", relPath);
		}
		return lock;
	}
	
	private CmsItemPath getOutputPath(CmsItemId itemId, String output) {
		
		CmsItemPath pathResult;
		
		if (output == null) {
			pathResult = itemId.getRepository().getItemId().withRelPath(itemId.getRelPath().getParent()).getRelPath();
			logger.debug("Output folder is not specified will default to items parent folder.");
		} else if (output.trim().isEmpty()) {
			pathResult = null; // Output path is explicitly set to empty, which is interpreted as repository root.
			logger.debug("Output folder is explicitly set to empty string which means repository root.");
		} else {
			pathResult = itemId.getRepository().getItemId().withRelPath(new CmsItemPath(output)).getRelPath();
			logger.debug("Output folder is specified: {}", output);
		}
		
		return pathResult;
	}

	private TransformerService getTransformerService(CmsItemId itemId, String stylesheet) {
		
		TransformerService resultService;
		
		if (stylesheet.startsWith("/")) {
			CmsItemId styleSheetItemId = itemId.getRepository().getItemId().withRelPath(new CmsItemPath(stylesheet));
			logger.debug("Using stylesheet from repo: {}", styleSheetItemId.getLogicalId());
			CmsItem styleSheetItem;
			try {
				 styleSheetItem = itemLookup.getItem(styleSheetItemId);
				 logger.debug("Using stylesheet from repo: {} {}", styleSheetItemId.getLogicalId(), styleSheetItem.getRevisionChanged());
			} catch (CmsItemNotFoundException e) {
				throw new IllegalArgumentException("Specified stylesheet does not exist at path: " + stylesheet, e);
			}
			
			// #1367 Now using a stylesheet factory method that provides caching without reading the content.
			resultService = transformerServiceFactory.buildTransformerService(styleSheetItem);
		} else {
			// TODO: Guard against very long string 'stylesheet'.
			// Use named built-in stylesheet.
			resultService = transformerServiceFactory.buildTransformerService(stylesheet);
		}
		
		return resultService;
	}
	
	private boolean pathExists(CmsRepository repo, CmsItemPath path) {
		
		CmsItemId itemIdOutput = repo.getItemId().withRelPath(path);
		boolean result = false;
		
		try {
			itemLookup.getItem(itemIdOutput);
			result = true;
		} catch (CmsItemNotFoundException e) {
			result = false;
		}
		
		return result;
	}
	
	private InputStream getInputStreamNotEmpty(InputStream inputStream) throws IOException, EmptyStreamException {
		int maxRead = 200;
		PushbackInputStream pushbackInputStream = new PushbackInputStream(inputStream, maxRead);
		byte[] bytes = new byte[maxRead];
		int len = pushbackInputStream.read(bytes, 0, maxRead);
		String data = new String(bytes, StandardCharsets.UTF_8);
		
		if (len == -1 || emptyExceptDeclaration(data)) { 
			throw new EmptyStreamException("Transform is empty");
		}
		
		byte[] copyOf = Arrays.copyOf(bytes, len); // Do not want to pushback 200 bytes if content is less.	
		pushbackInputStream.unread(copyOf);
		return pushbackInputStream;
	}

	static boolean emptyExceptDeclaration(String data) {
		// A text document has no declaration.
		int declarationEnd = data.indexOf("?>");
		return (declarationEnd < 0 ? data : data.substring(declarationEnd + 2)).trim().isEmpty();
	}

	/**
	 * @param contextItemId the schema is configured for the project of this item, unless given as a param
	 * @return null if schema validation is not requested, after verifying that it can be performed
	 */
	private TransformSchemaValidation getSchemaValidation(Map<String, String> params, CmsItemId contextItemId) {
		if (!Boolean.parseBoolean(params.get(PARAM_SCHEMA_VALIDATE))) {
			return null;
		}
		if (this.schemaService == null) {
			throw new IllegalStateException("Schema validation is requested (" + PARAM_SCHEMA_VALIDATE + ") but no schema service is configured.");
		}
		Optional<String> variant = getParamOptional(params, PARAM_SCHEMA_VARIANT);
		if (variant.isPresent() && !variant.get().equals(TransformSchemaValidation.SCHEMA_VARIANT_DITABASE) && !variant.get().equals(TransformSchemaValidation.SCHEMA_VARIANT_DITAMAP)) {
			throw new IllegalArgumentException("Unsupported " + PARAM_SCHEMA_VARIANT + ": " + variant.get());
		}
		return new TransformSchemaValidation(this.schemaService, contextItemId.getRepository(), getSchemaQualifiedName(params, contextItemId), variant);
	}

	/**
	 * Validates before the content is added to the patchset, see {@link TransformSchemaValidation#complete()}.
	 * @return the content to add to the patchset
	 */
	private static InputStream validateSchema(TransformSchemaValidation schemaValidation, CmsItemPath path, InputStream content) {
		return schemaValidation != null ? schemaValidation.validate(path, content) : content;
	}

	/**
	 * @return the param if given, otherwise the config option at project level (like ReleaseConfiguration in cms-release), empty for the built-in schema
	 */
	private Optional<String> getSchemaQualifiedName(Map<String, String> params, CmsItemId contextItemId) {
		Optional<String> param = getParamOptional(params, PARAM_SCHEMA_QUALIFIED_NAME);
		if (param.isPresent()) {
			return param;
		}
		// Project level is the first folder.
		CmsItemPath projectPath = contextItemId.getRelPath();
		while (projectPath != null && projectPath.getSize() > 1) {
			projectPath = projectPath.getParent();
		}
		CmsResourceContext context = repoLookup.getConfig(contextItemId.getRepository().getItemId(projectPath, null), CmsItemKind.Folder);
		if (context.hasConfigOption(PARAM_SCHEMA_QUALIFIED_NAME)) {
			return Optional.of(context.getConfigOption(PARAM_SCHEMA_QUALIFIED_NAME).getValueString());
		}
		return Optional.empty();
	}
	
	private Optional<String> getParamOptional(Map<String, String> params, String key) {
		String value = params.get(key);
		if (value == null || value.trim().isEmpty()) {
			return Optional.empty();
		}
		return Optional.of(value.trim());
	}

	private CmsItemPropertiesMap getProperties(CmsItemId baseId, TransformConfig config) {
		
		CmsItemPropertiesMap m = new CmsItemPropertiesMap();
		final boolean propertiesSuppress = Boolean.valueOf(config.getOptions().getParams().get("PropertiesSuppress"));
		
		// TODO: Include rev if configured to do so.
		baseId = baseId.withPegRev(null); // Remove revision to avoid commit on items that have not changed.
		
		if (!propertiesSuppress) {
			m.put(TRANSFORM_BASE_PROP_KEY, baseId.getLogicalId());
			m.put(TRANSFORM_NAME_PROP_KEY, config.getName());
		}
		return m;
	}
	
	private void addFolderExists(CmsPatchset patchset, CmsItemPath parentPath) {
		Iterator<CmsPatchItem> iterator = patchset.iterator();
		boolean addFolderExist = true;
		while (iterator.hasNext() && addFolderExist) {
			CmsPatchItem next = iterator.next();
			if (next instanceof FolderExist && next.getPath().compareTo(parentPath) == 0) {
				addFolderExist = false;
			}
		}

		if (addFolderExist) {
			patchset.add(new FolderExist(parentPath));

		}
	}
	
	private String decodeHref(String href) {
        href = java.net.URLDecoder.decode(href, StandardCharsets.UTF_8);
        return href;
	}
	
	
	private class EmptyStreamException extends Exception {

		private static final long serialVersionUID = 1L;
		
		public EmptyStreamException(String message) {
			super(message);
		}
		
	}
}
