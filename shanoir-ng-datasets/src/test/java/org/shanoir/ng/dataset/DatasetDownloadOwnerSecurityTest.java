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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.shanoir.ng.dataset.controler.DatasetApi;
import org.shanoir.ng.dataset.dto.DatasetDownloadData;
import org.shanoir.ng.dataset.dto.DatasetDownloadDataInput;
import org.shanoir.ng.dataset.dto.DatasetStudyCenter;
import org.shanoir.ng.dataset.modality.SegmentationDataset;
import org.shanoir.ng.dataset.model.Dataset;
import org.shanoir.ng.dataset.model.DatasetRightsDTO;
import org.shanoir.ng.dataset.repository.DatasetRepository;
import org.shanoir.ng.dataset.service.DatasetDownloaderServiceImpl;
import org.shanoir.ng.datasetacquisition.model.DatasetAcquisition;
import org.shanoir.ng.datasetacquisition.repository.DatasetAcquisitionRepository;
import org.shanoir.ng.examination.model.Examination;
import org.shanoir.ng.examination.repository.ExaminationRepository;
import org.shanoir.ng.shared.exception.RestServiceException;
import org.shanoir.ng.shared.model.Study;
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
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * An annotation can be downloaded by its owner, a reviewer or a study
 * administrator only, as in the viewer.
 */
@SpringBootTest
@ActiveProfiles("test")
public class DatasetDownloadOwnerSecurityTest {

    private static final long USER_ID = 2L;

    private static final long OTHER_USER_ID = 3L;

    private static final Long OWN = 10L;

    private static final Long OTHERS = 11L;

    private static final Long UNOWNED = 12L;

    private static final Long OTHER_CENTER = 13L;

    @Autowired
    private DatasetApi api;

    @MockitoBean
    private StudyRightsService rightsService;

    @MockitoBean
    private DatasetRepository datasetRepository;

    @MockitoBean
    private ExaminationRepository examinationRepository;

    @MockitoBean
    private DatasetAcquisitionRepository datasetAcquisitionRepository;

    @MockitoBean(name = "datasetDownloaderServiceImpl")
    private DatasetDownloaderServiceImpl downloaderService;

    @MockitoBean
    private ConnectionFactory connectionFactory;

    @MockitoBean
    private RabbitMqStudyUserService rabbitMqStudyUserService;

    private DatasetAcquisition acquisition;

    private List<StudyUserRight> rights;

    @BeforeEach
    public void setup() {
        Study study = new Study();
        study.setId(1L);
        acquisition = acquisition(1L, study);
        given(examinationRepository.findById(1L)).willReturn(Optional.of(acquisition.getExamination()));
        given(datasetAcquisitionRepository.findById(1L)).willReturn(Optional.of(acquisition));

        List<Dataset> all = List.of(segmentation(OWN, USER_ID), segmentation(OTHERS, OTHER_USER_ID), segmentation(UNOWNED, null));
        for (Dataset dataset : all) {
            given(datasetRepository.findById(dataset.getId())).willReturn(Optional.of(dataset));
            given(datasetRepository.findByIdWithDatasetFilesAndExaminationAndMetadata(dataset.getId())).willReturn(Optional.of(dataset));
            given(datasetRepository.findByIdWithProcessingAncestorsAndExaminationAndMetadata(dataset.getId())).willReturn(Optional.of(dataset));
            given(datasetRepository.findByIdWithExaminationRelationsAndRelatedStudies(dataset.getId())).willReturn(dataset);
            given(datasetRepository.findRightsDtoBaseById(dataset.getId())).willReturn(
                    new DatasetRightsDTO(dataset.getId(), 1L, 1L, 1L, Set.of(new DatasetRightsDTO.StudyIdDTO(1L))));
        }
        given(datasetRepository.findByIdsWithDatasetFilesAndExaminationAndMetadata(any())).willAnswer(call -> {
            Collection<Long> ids = call.getArgument(0);
            return new ArrayList<>(all.stream().filter(ds -> ids.contains(ds.getId())).toList());
        });
        given(datasetRepository.findByAcquisitionIdWithDatasetFilesAndExaminationAndMetadata(1L)).willReturn(new ArrayList<>(all));
        given(datasetRepository.findByExaminationIdWithDatasetFilesAndExaminationAndMetadata(1L)).willReturn(new ArrayList<>(all));
        Dataset otherCenter = segmentation(OTHER_CENTER, null);
        otherCenter.setDatasetAcquisition(acquisition(2L, study));
        List<Dataset> allOfStudy = new ArrayList<>(all);
        allOfStudy.add(otherCenter);
        given(datasetRepository.findByStudyIdWithDatasetFilesAndExaminationAndMetadata(1L)).willReturn(allOfStudy);
        given(datasetRepository.getDatasetsByAcquisitionAndExaminationIds(any(), any())).willReturn(Set.of(
                new DatasetStudyCenter(OWN, 1L, 1L, USER_ID),
                new DatasetStudyCenter(OTHERS, 1L, 1L, OTHER_USER_ID),
                new DatasetStudyCenter(UNOWNED, 1L, 1L, null)));

        given(rightsService.hasRightOnStudy(anyLong(), anyString()))
                .willAnswer(call -> rights.contains(StudyUserRight.valueOf(call.getArgument(1))));
        given(rightsService.hasRightOnStudies(anySet(), anyString())).willAnswer(call -> call.getArgument(0));
        given(rightsService.hasRightOnCenter(anyLong(), anyLong())).willReturn(true);
        given(rightsService.hasRightOnCenter(anySet(), anyLong())).willReturn(true);
        givenRights(StudyUserRight.CAN_SEE_ALL, StudyUserRight.CAN_DOWNLOAD, StudyUserRight.CAN_ANNOTATE);
    }

    @Test
    @WithMockKeycloakUser(id = USER_ID, username = "annotator", authorities = { "ROLE_USER" })
    public void annotatorCanNotDownloadTheAnnotationOfAnother() throws Exception {
        assertThrows(AccessDeniedException.class, () -> api.downloadDatasetById(OTHERS, null, "dcm", new MockHttpServletResponse()));
        assertThat(downloadedIds()).isEmpty();

        api.downloadDatasetById(OWN, null, "dcm", new MockHttpServletResponse());
        api.downloadDatasetById(UNOWNED, null, "dcm", new MockHttpServletResponse());
        assertThat(downloadedIds()).containsExactlyInAnyOrder(OWN, UNOWNED);
    }

    @Test
    @WithMockKeycloakUser(id = USER_ID, username = "annotator", authorities = { "ROLE_USER" })
    public void annotatorCanNotReadTheDicomMetadataOfAnother() throws Exception {
        assertThrows(AccessDeniedException.class, () -> api.getDicomMetadataByDatasetId(OTHERS));

        // no file in these datasets: allowed, without content
        assertEquals(HttpStatus.NO_CONTENT, api.getDicomMetadataByDatasetId(OWN).getStatusCode());
        assertEquals(HttpStatus.NO_CONTENT, api.getDicomMetadataByDatasetId(UNOWNED).getStatusCode());
    }

    @Test
    @WithMockKeycloakUser(id = USER_ID, username = "annotator", authorities = { "ROLE_USER" })
    public void selectionLeavesOutTheAnnotationOfAnother() throws Exception {
        api.massiveDownloadByDatasetIds(new ArrayList<>(List.of(OWN, OTHERS, UNOWNED)), "dcm", null, null, new MockHttpServletResponse());
        assertThat(downloadedIds()).containsExactlyInAnyOrder(OWN, UNOWNED);
    }

    @Test
    @WithMockKeycloakUser(id = USER_ID, username = "annotator", authorities = { "ROLE_USER" })
    public void selectionWithNothingAllowedIsForbidden() throws Exception {
        RestServiceException e = assertThrows(RestServiceException.class,
                () -> api.massiveDownloadByDatasetIds(new ArrayList<>(List.of(OTHERS)), "dcm", null, null, new MockHttpServletResponse()));
        assertEquals(403, e.getErrorModel().getCode());
        assertThat(downloadedIds()).isEmpty();
    }

    @Test
    @WithMockKeycloakUser(id = USER_ID, username = "annotator", authorities = { "ROLE_USER" })
    public void acquisitionLeavesOutTheAnnotationOfAnother() throws Exception {
        api.massiveDownloadByAcquisitionId(1L, "dcm", new MockHttpServletResponse());
        assertThat(downloadedIds()).containsExactlyInAnyOrder(OWN, UNOWNED);
    }

    @Test
    @WithMockKeycloakUser(id = USER_ID, username = "annotator", authorities = { "ROLE_USER" })
    public void examinationLeavesOutTheAnnotationOfAnother() throws Exception {
        api.massiveDownloadByExaminationId(1L, "dcm", new MockHttpServletResponse());
        assertThat(downloadedIds()).containsExactlyInAnyOrder(OWN, UNOWNED);
    }

    @Test
    @WithMockKeycloakUser(id = USER_ID, username = "annotator", authorities = { "ROLE_USER" })
    public void studyLeavesOutTheAnnotationOfAnotherAndTheOtherCenters() throws Exception {
        api.massiveDownloadByStudyId(1L, "dcm", new MockHttpServletResponse());
        assertThat(downloadedIds()).containsExactlyInAnyOrder(OWN, UNOWNED);
    }

    @Test
    @WithMockKeycloakUser(id = USER_ID, username = "annotator", authorities = { "ROLE_USER" })
    public void downloadDataLeavesOutTheAnnotationOfAnother() {
        List<DatasetDownloadData> data = api.getDownloadData(new DatasetDownloadDataInput()).getBody();
        assertThat(data).extracting(DatasetDownloadData::getId).containsExactlyInAnyOrder(OWN, UNOWNED);
        assertThat(data).allMatch(DatasetDownloadData::isCanDownload);
    }

    @Test
    @WithMockKeycloakUser(id = USER_ID, username = "reviewer", authorities = { "ROLE_USER" })
    public void reviewerCanDownloadEveryAnnotation() throws Exception {
        givenRights(StudyUserRight.CAN_SEE_ALL, StudyUserRight.CAN_DOWNLOAD, StudyUserRight.CAN_ANNOTATE_REVIEW);
        api.downloadDatasetById(OTHERS, null, "dcm", new MockHttpServletResponse());
        assertThat(downloadedIds()).containsExactly(OTHERS);
        Mockito.clearInvocations(downloaderService);
        api.massiveDownloadByExaminationId(1L, "dcm", new MockHttpServletResponse());
        assertThat(downloadedIds()).containsExactlyInAnyOrder(OWN, OTHERS, UNOWNED);
    }

    @Test
    @WithMockKeycloakUser(id = USER_ID, username = "admin", authorities = { "ROLE_ADMIN" })
    public void adminCanDownloadEveryAnnotation() throws Exception {
        givenRights();
        api.massiveDownloadByDatasetIds(new ArrayList<>(List.of(OWN, OTHERS, UNOWNED)), "dcm", null, null, new MockHttpServletResponse());
        assertThat(downloadedIds()).containsExactlyInAnyOrder(OWN, OTHERS, UNOWNED);
        assertThat(api.getDownloadData(new DatasetDownloadDataInput()).getBody()).hasSize(3);
    }

    private void givenRights(StudyUserRight... userRights) {
        rights = Arrays.asList(userRights);
        StudyUser studyUser = new StudyUser();
        studyUser.setStudyId(1L);
        studyUser.setConfirmed(true);
        studyUser.setStudyUserRights(rights);
        studyUser.setCenterIds(List.of(1L));
        given(rightsService.getUserRights()).willReturn(new UserRights(List.of(studyUser)));
    }

    /** An acquisition of an examination, both with the id of their center. */
    private DatasetAcquisition acquisition(Long centerId, Study study) {
        Examination examination = ModelsUtil.createExamination();
        examination.setId(centerId);
        examination.setCenterId(centerId);
        examination.setStudy(study);
        DatasetAcquisition result = ModelsUtil.createDatasetAcq();
        result.setId(centerId);
        result.setExamination(examination);
        return result;
    }

    private Dataset segmentation(Long id, Long ownerId) {
        SegmentationDataset dataset = new SegmentationDataset();
        dataset.setId(id);
        dataset.setStudyId(1L);
        dataset.setUserId(ownerId);
        dataset.setDatasetAcquisition(acquisition);
        return dataset;
    }

    /** The ids of the datasets handed over to the downloader. */
    @SuppressWarnings("unchecked")
    private List<Long> downloadedIds() {
        return Mockito.mockingDetails(downloaderService).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("massiveDownload"))
                .flatMap(call -> ((List<Dataset>) call.getArgument(1)).stream())
                .map(Dataset::getId)
                .toList();
    }

}
