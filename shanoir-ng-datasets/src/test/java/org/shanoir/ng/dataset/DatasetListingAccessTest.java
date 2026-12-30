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

package org.shanoir.ng.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shanoir.ng.dataset.modality.MrDataset;
import org.shanoir.ng.dataset.model.Dataset;
import org.shanoir.ng.dataset.repository.DatasetRepository;
import org.shanoir.ng.dataset.service.DatasetService;
import org.shanoir.ng.processing.model.DatasetProcessing;
import org.shanoir.ng.processing.repository.DatasetProcessingRepository;
import org.shanoir.ng.shared.security.rights.StudyUserRight;
import org.shanoir.ng.study.rights.StudyRightsService;
import org.shanoir.ng.study.rights.StudyUser;
import org.shanoir.ng.study.rights.UserRights;
import org.shanoir.ng.study.rights.ampq.RabbitMqStudyUserService;
import org.shanoir.ng.utils.ModelsUtil;
import org.shanoir.ng.utils.usermock.WithMockKeycloakUser;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Listing of datasets with and without a processing, with the real queries
 * and access filter. The service is called outside any transaction, as from
 * the controller.
 */
@SpringBootTest
@ActiveProfiles("test")
public class DatasetListingAccessTest {

    @Autowired
    private DatasetService service;

    @Autowired
    private DatasetRepository datasetRepository;

    @Autowired
    private DatasetProcessingRepository processingRepository;

    @MockitoBean
    private StudyRightsService rightsService;

    @MockitoBean
    private ConnectionFactory connectionFactory;

    @MockitoBean
    private RabbitMqStudyUserService rabbitMqStudyUserService;

    private final List<Dataset> outputs = new ArrayList<>();

    @BeforeEach
    void setUp() {
        // CAN_SEE_ALL on [study 1, center 1]: dataset 1 only, not dataset 2 (center 2) nor 3 (study 3)
        StudyUser studyUser = new StudyUser();
        studyUser.setStudyId(1L);
        studyUser.setStudyUserRights(List.of(StudyUserRight.CAN_SEE_ALL));
        studyUser.setCenterIds(List.of(1L));
        given(rightsService.hasRightOnStudy(1L, StudyUserRight.CAN_SEE_ALL.name())).willReturn(true);
        given(rightsService.hasRightOnCenter(1L, 1L)).willReturn(true);
        given(rightsService.getUserRights()).willReturn(new UserRights(List.of(studyUser)));
    }

    @AfterEach
    void tearDown() {
        for (Dataset output : outputs.reversed()) {
            datasetRepository.deleteById(output.getId());
            processingRepository.deleteById(output.getDatasetProcessing().getId());
        }
    }

    @Test
    @WithMockKeycloakUser(id = 2L, username = "logged", authorities = { "ROLE_USER" })
    void listsTheDatasetsOfAnExaminationAndTheirOutputs() {
        Dataset input = datasetRepository.findById(1L).orElseThrow();
        Dataset output = saveOutput(1L, input);
        // its first input comes from examination 2
        Dataset mixedOutput = saveOutput(1L, saveOutput(1L, datasetRepository.findById(2L).orElseThrow()), input);
        Dataset outputInOtherStudy = saveOutput(3L, input);

        assertThat(service.findDatasetAndOutputByExaminationId(1L)).extracting(Dataset::getId)
                .contains(1L, output.getId(), mixedOutput.getId())
                .doesNotContain(outputInOtherStudy.getId());
    }

    @Test
    @WithMockKeycloakUser(id = 2L, username = "logged", authorities = { "ROLE_USER" })
    void findByIdInLeavesOutDatasetsTheUserCannotSee() {
        assertThat(service.findByIdIn(List.of(1L, 2L, 3L))).extracting(Dataset::getId).containsExactly(1L);
    }

    @Test
    @WithMockKeycloakUser(id = 2L, username = "logged", authorities = { "ROLE_USER" })
    void findByIdInReturnsAnOutputOfAnOutput() {
        Dataset output = saveOutput(1L, datasetRepository.findById(1L).orElseThrow());
        Dataset outputOfOutput = saveOutput(1L, output);

        assertThat(service.findByIdIn(List.of(outputOfOutput.getId()))).extracting(Dataset::getCenterId).containsExactly(1L);
    }

    private Dataset saveOutput(Long studyId, Dataset... inputs) {
        DatasetProcessing processing = new DatasetProcessing();
        processing.setStudyId(studyId);
        processing.setInputDatasets(List.of(inputs));
        MrDataset output = ModelsUtil.createMrDataset();
        output.setDatasetAcquisition(null);
        output.setStudyId(studyId);
        output.setDatasetProcessing(processingRepository.save(processing));
        outputs.add(datasetRepository.save(output));
        return outputs.getLast();
    }
}
