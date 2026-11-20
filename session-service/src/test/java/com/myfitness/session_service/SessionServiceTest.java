package com.myfitness.session_service;

import com.myfitness.session_service.dto.CreateExerciseSetRequest;
import com.myfitness.session_service.dto.CreateSessionExerciseRequest;
import com.myfitness.session_service.dto.CreateSessionRequest;
import com.myfitness.session_service.dto.ExerciseSetDto;
import com.myfitness.session_service.dto.SessionExerciseDto;
import com.myfitness.session_service.dto.SessionResponse;
import com.myfitness.session_service.dto.SessionSummaryResponse;
import com.myfitness.session_service.entity.SessionEntity;
import com.myfitness.session_service.event.SessionCompletedEvent;
import com.myfitness.session_service.exception.ResourceNotFoundException;
import com.myfitness.session_service.mapper.SessionMapper;
import com.myfitness.session_service.repository.SessionRepository;
import com.myfitness.session_service.service.SessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SessionServiceTest {

    private static final String USER_EMAIL = "jamil@zielrep.app";
    private static final String TOPIC_WORKOUT_COMPLETED = "workout-completed-topic";

    @Mock
    private SessionRepository sessionRepository;

    @Mock
    private SessionMapper sessionMapper;

    @Mock
    private KafkaTemplate<String, Object> kafkaTemplate;

    @InjectMocks
    private SessionService sessionService;

    private UUID sessionId;
    private UUID routineId;
    private UUID exerciseId;
    private Instant startTime;
    private Instant endTime;
    private CreateSessionRequest createRequest;
    private SessionEntity sessionEntity;

    @BeforeEach
    void setUp() {
        sessionId = UUID.randomUUID();
        routineId = UUID.randomUUID();
        exerciseId = UUID.randomUUID();
        startTime = Instant.now().minus(1, ChronoUnit.HOURS);
        endTime = Instant.now();

        CreateExerciseSetRequest setRequest = new CreateExerciseSetRequest(
                1, 10, 60.0, 8.5, true
        );
        CreateSessionExerciseRequest exerciseRequest = new CreateSessionExerciseRequest(
                exerciseId, 0, "Controlar fase excéntrica", List.of(setRequest)
        );
        createRequest = new CreateSessionRequest(
                routineId,
                "Upper Body Hypertrophy",
                startTime,
                endTime,
                "Buena congestión",
                List.of(exerciseRequest)
        );

        sessionEntity = SessionEntity.builder()
                .id(sessionId)
                .userEmail(USER_EMAIL)
                .routineId(routineId)
                .name("Upper Body Hypertrophy")
                .startTime(startTime)
                .endTime(endTime)
                .notes("Buena congestión")
                .build();
    }

    @Test
    @DisplayName("saveSession: debe mapear, guardar la sesión y publicar evento en Kafka")
    void saveSession_ShouldMapSaveAndPublishKafkaEvent() {
        when(sessionMapper.toEntity(createRequest, USER_EMAIL)).thenReturn(sessionEntity);
        when(sessionRepository.save(sessionEntity)).thenReturn(sessionEntity);

        sessionService.saveSession(USER_EMAIL, createRequest);

        verify(sessionMapper).toEntity(createRequest, USER_EMAIL);
        verify(sessionRepository).save(sessionEntity);
        verify(kafkaTemplate).send(
                eq(TOPIC_WORKOUT_COMPLETED),
                eq(USER_EMAIL),
                any(SessionCompletedEvent.class)
        );
    }

    @Test
    @DisplayName("saveSession: debe permitir entrenamiento libre (routineId null) y publicar evento")
    void saveSession_WhenFreestyleWorkout_ShouldSaveAndPublishEvent() {
        CreateSessionRequest freestyleRequest = new CreateSessionRequest(
                null,
                "Freestyle Pull",
                startTime,
                endTime,
                null,
                createRequest.exercises()
        );
        SessionEntity freestyleEntity = SessionEntity.builder()
                .id(sessionId)
                .userEmail(USER_EMAIL)
                .routineId(null)
                .name("Freestyle Pull")
                .startTime(startTime)
                .endTime(endTime)
                .build();

        when(sessionMapper.toEntity(freestyleRequest, USER_EMAIL)).thenReturn(freestyleEntity);
        when(sessionRepository.save(freestyleEntity)).thenReturn(freestyleEntity);

        sessionService.saveSession(USER_EMAIL, freestyleRequest);

        verify(sessionRepository).save(freestyleEntity);
        verify(kafkaTemplate).send(
                eq(TOPIC_WORKOUT_COMPLETED),
                eq(USER_EMAIL),
                any(SessionCompletedEvent.class)
        );
    }

    @Test
    @DisplayName("deleteSession: debe eliminar la sesión y retornar true cuando existe")
    void deleteSession_WhenSessionExists_ShouldDeleteAndReturnTrue() {
        when(sessionRepository.findSessionByIdAndUserEmail(sessionId, USER_EMAIL))
                .thenReturn(Optional.of(sessionEntity));

        boolean result = sessionService.deleteSession(USER_EMAIL, sessionId);

        assertTrue(result);
        verify(sessionRepository).delete(sessionEntity);
    }

    @Test
    @DisplayName("deleteSession: debe lanzar ResourceNotFoundException si la sesión no existe")
    void deleteSession_WhenSessionDoesNotExist_ShouldThrowException() {
        when(sessionRepository.findSessionByIdAndUserEmail(sessionId, USER_EMAIL))
                .thenReturn(Optional.empty());

        ResourceNotFoundException exception = assertThrows(
                ResourceNotFoundException.class,
                () -> sessionService.deleteSession(USER_EMAIL, sessionId)
        );

        assertEquals("Session with id '" + sessionId + "' not found.", exception.getMessage());
        verify(sessionRepository, never()).delete(any());
    }

    @Test
    @DisplayName("getAllUserSessions: debe retornar página mapeada de SessionSummaryResponse")
    void getAllUserSessions_ShouldReturnMappedPage() {
        Pageable pageable = PageRequest.of(0, 10);
        Page<SessionEntity> entityPage = new PageImpl<>(List.of(sessionEntity), pageable, 1);
        SessionSummaryResponse summaryResponse = new SessionSummaryResponse(
                sessionId, routineId, "Upper Body Hypertrophy", startTime, endTime
        );

        when(sessionRepository.findUserSessions(USER_EMAIL, pageable)).thenReturn(entityPage);
        when(sessionMapper.toSessionSummaryResponse(sessionEntity)).thenReturn(summaryResponse);

        Page<SessionSummaryResponse> result = sessionService.getAllUserSessions(USER_EMAIL, pageable);

        assertNotNull(result);
        assertEquals(1, result.getTotalElements());
        assertEquals(summaryResponse, result.getContent().get(0));
        verify(sessionRepository).findUserSessions(USER_EMAIL, pageable);
        verify(sessionMapper).toSessionSummaryResponse(sessionEntity);
    }

    @Test
    @DisplayName("getAllUserSessions: debe retornar página vacía cuando el usuario no tiene sesiones")
    void getAllUserSessions_WhenNoSessions_ShouldReturnEmptyPage() {
        Pageable pageable = PageRequest.of(0, 10);
        when(sessionRepository.findUserSessions(USER_EMAIL, pageable)).thenReturn(Page.empty(pageable));

        Page<SessionSummaryResponse> result = sessionService.getAllUserSessions(USER_EMAIL, pageable);

        assertTrue(result.isEmpty());
        verify(sessionMapper, never()).toSessionSummaryResponse(any());
    }

    @Test
    @DisplayName("getUserSessionById: debe retornar SessionResponse cuando la sesión pertenece al usuario")
    void getUserSessionById_WhenSessionExists_ShouldReturnResponse() {
        ExerciseSetDto setDto = new ExerciseSetDto(UUID.randomUUID(), 1, 10, 60.0, 8.5, true);
        SessionExerciseDto exerciseDto = new SessionExerciseDto(
                UUID.randomUUID(), exerciseId, 0, "Controlar fase excéntrica", List.of(setDto)
        );
        SessionResponse expectedResponse = new SessionResponse(
                sessionId,
                routineId,
                "Upper Body Hypertrophy",
                startTime,
                endTime,
                "Buena congestión",
                List.of(exerciseDto)
        );

        when(sessionRepository.findSessionByIdAndUserEmail(sessionId, USER_EMAIL))
                .thenReturn(Optional.of(sessionEntity));
        when(sessionMapper.toSessionResponse(sessionEntity)).thenReturn(expectedResponse);

        SessionResponse result = sessionService.getUserSessionById(USER_EMAIL, sessionId);

        assertNotNull(result);
        assertEquals(sessionId, result.id());
        assertEquals("Upper Body Hypertrophy", result.name());
        assertEquals(1, result.exercises().size());
        verify(sessionMapper).toSessionResponse(sessionEntity);
    }

    @Test
    @DisplayName("getUserSessionById: debe lanzar ResourceNotFoundException si no encuentra la sesión")
    void getUserSessionById_WhenSessionDoesNotExist_ShouldThrowException() {
        when(sessionRepository.findSessionByIdAndUserEmail(sessionId, USER_EMAIL))
                .thenReturn(Optional.empty());

        ResourceNotFoundException exception = assertThrows(
                ResourceNotFoundException.class,
                () -> sessionService.getUserSessionById(USER_EMAIL, sessionId)
        );

        assertEquals("Session with id '" + sessionId + "' not found.", exception.getMessage());
        verify(sessionMapper, never()).toSessionResponse(any());
    }
}