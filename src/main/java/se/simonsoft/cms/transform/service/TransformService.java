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

import se.simonsoft.cms.item.CmsItem;
import se.simonsoft.cms.item.CmsItemId;
import se.simonsoft.cms.transform.config.databind.TransformConfig;
import se.simonsoft.cms.transform.config.databind.TransformImportOptions;

import java.util.Set;

public interface TransformService {
	
	/**
	 * @return the transformed items, nothing is locked or committed if the param dryrun is true
	 * @throws TransformDryRunException if the param dryrun is true and the transform would fail validation or locking
	 */
	TransformResult transform(CmsItemId item, TransformConfig config);

	Set<CmsItemId> importItem(CmsItemId itemId, TransformImportOptions config);

	/**
	 * @param itemId
	 * @param config
	 * @return the folder CmsItem where validation was performed
	 */
	CmsItem importItemValidate(CmsItemId itemId, TransformImportOptions config);
}
