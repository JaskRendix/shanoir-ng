/**
 * Shanoir NG - Import, manage and share neuroimaging data
 * Copyright (C) 2009-2019 Inria - https://www.inria.fr/
 * Contact us on https://project.inria.fr/shanoir/
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see https://www.gnu.org/licenses/gpl-3.0.html
 */

package org.shanoir.ng.dicom.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.shanoir.ng.utils.assertion.AssertUtils.assertAccessAuthorized;
import static org.shanoir.ng.utils.assertion.AssertUtils.assertAccessDenied;

import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shanoir.ng.dataset.modality.SegmentationDataset;
import org.shanoir.ng.dataset.repository.DatasetRepository;
import org.shanoir.ng.examination.model.Examination;
import org.shanoir.ng.examination.repository.ExaminationRepository;
import org.shanoir.ng.shared.exception.ShanoirException;
import org.shanoir.ng.shared.model.Study;
import org.shanoir.ng.study.rights.StudyRightsService;
import org.shanoir.ng.study.rights.ampq.RabbitMqStudyUserService;
import org.shanoir.ng.utils.usermock.WithMockKeycloakUser;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * DICOMWebApi security test.
 */
@SpringBootTest
@ActiveProfiles("test")
public class DICOMWebApiSecurityTest {

    private static final long OWNER_ID = 2L;

    private static final long OTHER_ANNOTATOR_ID = 3L;

    private static final String EXAMINATION_UID = StudyInstanceUIDAndSubjectNameHandler.PREFIX + "42";

    private static final String SEG_UID = SeriesInstanceUIDHandler.DATASET_PREFIX + "500";

    @Autowired
    private DICOMWebApi api;

    @MockitoBean
    private StudyRightsService rightsService;

    @MockitoBean
    private ExaminationRepository examinationRepository;

    @MockitoBean
    private DatasetRepository datasetRepository;

    @MockitoBean
    private ConnectionFactory connectionFactory;

    @MockitoBean
    private RabbitMqStudyUserService rabbitMqStudyUserService;

    @BeforeEach
    public void setup() {
        Study study = new Study();
        study.setId(1L);
        Examination examination = new Examination();
        examination.setId(42L);
        examination.setStudy(study);
        examination.setCenterId(1L);
        given(examinationRepository.findById(42L)).willReturn(Optional.of(examination));

        SegmentationDataset segmentation = new SegmentationDataset();
        segmentation.setId(500L);
        segmentation.setStudyId(1L);
        segmentation.setUserId(OWNER_ID);
        given(datasetRepository.findById(500L)).willReturn(Optional.of(segmentation));

        given(rightsService.hasRightOnStudy(1L, "CAN_SEE_ALL")).willReturn(true);
        given(rightsService.hasRightOnStudy(1L, "CAN_ANNOTATE")).willReturn(true);
        given(rightsService.hasRightOnCenter(anyLong(), any())).willReturn(true);
    }

    @Test
    @WithMockKeycloakUser(id = OWNER_ID, username = "owner", authorities = { "ROLE_USER" })
    public void ownerCanReadTheMetadata() throws ShanoirException {
        assertAccessAuthorized(api::findSerieMetadataOfStudy, EXAMINATION_UID, SEG_UID);
    }

    @Test
    @WithMockKeycloakUser(id = OTHER_ANNOTATOR_ID, username = "other", authorities = { "ROLE_USER" })
    public void otherAnnotatorCanNotReadTheMetadata() throws ShanoirException {
        assertAccessDenied(api::findSerieMetadataOfStudy, EXAMINATION_UID, SEG_UID);
    }

}
