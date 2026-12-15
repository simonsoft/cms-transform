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
package se.simonsoft.cms.transform.testconfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.DevServicesContext;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.inject.Provider;
import org.apache.solr.client.solrj.SolrClient;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.tmatesoft.svn.core.io.SVNRepository;
import se.simonsoft.cms.item.CmsRepository;
import se.simonsoft.cms.item.RepoRevision;
import se.simonsoft.cms.item.commit.CmsCommit;
import se.simonsoft.cms.item.info.CmsItemLookup;
import se.simonsoft.cms.item.info.CmsRepositoryLookup;
import se.simonsoft.cms.item.naming.CmsItemNameFactory;
import se.simonsoft.cms.reporting.CmsItemLookupReporting;
import se.simonsoft.cms.xmlsource.handler.s9api.XmlSourceReaderS9api;
import se.simonsoft.cms.xmlsource.transform.TransformerServiceFactory;

/** The extensions own the servers; each test gets a fresh SVN repository and an empty Solr core. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class SvnDatasetTest {

	private DevServicesContext devServices;

	@Inject protected CmsRepository repo;
	@Inject protected CmsCommit commit;
	@Inject protected CmsItemLookup lookup;
	@Inject protected CmsRepositoryLookup repoLookup;
	@Inject protected CmsItemLookupReporting lookupReporting;
	@Inject protected CmsItemNameFactory nameFactory;
	@Inject protected TransformerServiceFactory transformerServiceFactory;
	@Inject protected XmlSourceReaderS9api sourceReader;
	@Inject protected Provider<SVNRepository> svn;
	@Inject @Named("repositem") Provider<SolrClient> repositem;
	protected SolrClient solr;

	@BeforeAll
	protected void requireManagedServices() {
		requireManagedProperty("quarkus.solr.clients.repositem.url");
		requireManagedProperty("quarkus.svn.hostname");
		requireManagedProperty("quarkus.svn.port");
		requireManagedProperty("quarkus.svn.svnadmin");
		solr = repositem.get();
	}

	private void requireManagedProperty(String property) {
		String managed = devServices.devServicesProperties().get(property);
		assertTrue(managed != null && !managed.isBlank(), "No Dev Services-owned value for " + property);
		assertEquals(managed, ConfigProvider.getConfig().getValue(property, String.class),
				"Configured value differs from Dev Services for " + property);
	}

	@BeforeEach
	public void loadDataset() throws Exception {
		svn.get().getLatestRevision(); // Resolve the session and load the unchanged repository.xml fixture.
	}

	protected String revisionProperty(RepoRevision revision, String name) throws Exception {
		return svn.get().getRevisionProperties(revision.getNumber(), null).getStringValue(name);
	}

	@AfterEach
	public void clearIndex() throws Exception {
		solr.deleteByQuery("*:*");
		solr.commit();
	}
}
