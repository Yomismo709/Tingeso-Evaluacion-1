package com.example.demo.service;

import com.example.demo.dto.*;
import com.example.demo.exception.BusinessRuleException;
import com.example.demo.exception.DuplicateResourceException;
import com.example.demo.exception.ResourceNotFoundException;
import com.example.demo.model.StudyPlan;
import com.example.demo.model.Subject;
import com.example.demo.repository.StudyPlanRepository;
import com.example.demo.repository.SubjectRepository;
import com.example.demo.repository.EnrollmentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class SubjectService {

    private final SubjectRepository subjectRepository;
    private final StudyPlanRepository studyPlanRepository;
    private final EnrollmentRepository enrollmentRepository;

    /**
     * Épica 3: Gestión de asignaturas y prerrequisitos.
     * Obtiene todas las asignaturas de un plan de estudios (con sus prerrequisitos), verificando que el plan exista.
     */
    @Transactional(readOnly = true)
    public List<SubjectResponse> getSubjectsByStudyPlan(Long studyPlanId) {
        verifyStudyPlanExists(studyPlanId);
        return subjectRepository.findByStudyPlanIdWithPrerequisites(studyPlanId).stream()
                .map(this::mapToResponse)
                .collect(Collectors.toList());
    }

    /**
     * Épica 3: Gestión de asignaturas y prerrequisitos.
     * Obtiene las asignaturas de un plan filtradas por semestre, verificando que el plan exista
     * y que el semestre esté en el rango válido (1 a 4).
     */
    @Transactional(readOnly = true)
    public List<SubjectResponse> getSubjectsByStudyPlanAndSemester(Long studyPlanId, Integer semester) {
        verifyStudyPlanExists(studyPlanId);
        if (semester < 1 || semester > 4) {
            throw new BusinessRuleException("Semester must be between 1 and 4.");
        }
        return subjectRepository.findByStudyPlanIdAndSemester(studyPlanId, semester).stream()
                .map(this::mapToResponse)
                .collect(Collectors.toList());
    }

    /**
     * Épica 3: Gestión de asignaturas y prerrequisitos.
     * Obtiene una asignatura por su ID verificando que pertenezca al plan de estudios indicado.
     */
    @Transactional(readOnly = true)
    public SubjectResponse getSubjectById(Long studyPlanId, Long id) {
        verifyStudyPlanExists(studyPlanId);
        Subject subject = subjectRepository.findByIdWithPrerequisites(id)
                .filter(s -> s.getStudyPlan().getId().equals(studyPlanId))
                .orElseThrow(() -> new ResourceNotFoundException("Subject not found with ID: " + id + " in study plan ID: " + studyPlanId));
        return mapToResponse(subject);
    }

    /**
     * Épica 3: Gestión de asignaturas y prerrequisitos.
     * Busca una asignatura por su código normalizado dentro de un plan de estudios existente.
     */
    @Transactional(readOnly = true)
    public SubjectResponse getSubjectByCode(Long studyPlanId, String code) {
        verifyStudyPlanExists(studyPlanId);
        Subject subject = subjectRepository.findByCodeAndStudyPlanId(code.trim().toUpperCase(), studyPlanId)
                .orElseThrow(() -> new ResourceNotFoundException("Subject not found with code: " + code + " in study plan ID: " + studyPlanId));
        return mapToResponse(subject);
    }

    /**
     * Épica 3: Gestión de asignaturas y prerrequisitos.
     * Crea una asignatura en un plan de estudios verificando:
     * - Existencia del plan y unicidad del código dentro del plan.
     * - Horas semanales TEL no negativas y con suma estrictamente menor a 8.
     * - Créditos SCT entre 1 y 7, y semestre entre 1 y 4.
     * - Entre 0 y 3 prerrequisitos del mismo plan y de semestres estrictamente anteriores.
     */
    @Transactional
    public SubjectResponse createSubject(Long studyPlanId, SubjectCreateRequest request) {
        StudyPlan studyPlan = studyPlanRepository.findById(studyPlanId)
                .orElseThrow(() -> new ResourceNotFoundException("Study plan not found with ID: " + studyPlanId));

        String normalizedCode = request.getCode().trim().toUpperCase();
        if (subjectRepository.existsByCodeAndStudyPlanId(normalizedCode, studyPlanId)) {
            throw new DuplicateResourceException("A subject with code '" + normalizedCode + "' already exists in this study plan.");
        }

        validateWeeklyHours(request.getHoursTheory(), request.getHoursExercise(), request.getHoursLab());
        validateSct(request.getCreditsSct());
        validateSemester(request.getSemester());

        Set<Subject> prerequisites = resolvePrerequisites(
                studyPlanId,
                null,
                request.getSemester(),
                request.getPrerequisiteIds(),
                request.getPrerequisiteCodes()
        );

        Subject subject = Subject.builder()
                .code(normalizedCode)
                .name(request.getName().trim())
                .semester(request.getSemester())
                .hoursTheory(request.getHoursTheory())
                .hoursExercise(request.getHoursExercise())
                .hoursLab(request.getHoursLab())
                .creditsSct(request.getCreditsSct())
                .studyPlan(studyPlan)
                .prerequisites(prerequisites)
                .build();

        Subject saved = subjectRepository.save(subject);
        return mapToResponse(saved);
    }

    /**
     * Épica 3: Gestión de asignaturas y prerrequisitos.
     * Actualiza una asignatura verificando horas TEL (< 8), SCT (1-7), semestre (1-4), validez de prerrequisitos
     * y que un cambio de semestre no deje inválidas a otras asignaturas que la tengan como prerrequisito.
     */
    @Transactional
    public SubjectResponse updateSubject(Long studyPlanId, Long id, SubjectUpdateRequest request) {
        verifyStudyPlanExists(studyPlanId);
        Subject subject = subjectRepository.findByIdWithPrerequisites(id)
                .filter(s -> s.getStudyPlan().getId().equals(studyPlanId))
                .orElseThrow(() -> new ResourceNotFoundException("Subject not found with ID: " + id + " in study plan ID: " + studyPlanId));

        validateWeeklyHours(request.getHoursTheory(), request.getHoursExercise(), request.getHoursLab());
        validateSct(request.getCreditsSct());
        validateSemester(request.getSemester());

        // Rule: If semester changed, ensure dependent subjects don't become invalid
        if (!subject.getSemester().equals(request.getSemester())) {
            List<Subject> dependents = subjectRepository.findByPrerequisitesContaining(subject);
            for (Subject dependent : dependents) {
                if (dependent.getSemester() <= request.getSemester()) {
                    throw new BusinessRuleException("Cannot move subject to semester " + request.getSemester() 
                            + " because dependent subject '" + dependent.getCode() 
                            + "' is in semester " + dependent.getSemester() + ".");
                }
            }
        }

        Set<Subject> prerequisites = resolvePrerequisites(
                studyPlanId,
                subject.getId(),
                request.getSemester(),
                request.getPrerequisiteIds(),
                request.getPrerequisiteCodes()
        );

        subject.setName(request.getName().trim());
        subject.setSemester(request.getSemester());
        subject.setHoursTheory(request.getHoursTheory());
        subject.setHoursExercise(request.getHoursExercise());
        subject.setHoursLab(request.getHoursLab());
        subject.setCreditsSct(request.getCreditsSct());
        subject.setPrerequisites(prerequisites);

        Subject updated = subjectRepository.save(subject);
        return mapToResponse(updated);
    }

    /**
     * Épica 3: Gestión de asignaturas y prerrequisitos.
     * Elimina físicamente una asignatura verificando que no sea prerrequisito de otras asignaturas del plan.
     */
    @Transactional
    public void deleteSubject(Long studyPlanId, Long id) {
        verifyStudyPlanExists(studyPlanId);
        Subject subject = subjectRepository.findById(id)
                .filter(s -> s.getStudyPlan().getId().equals(studyPlanId))
                .orElseThrow(() -> new ResourceNotFoundException("Subject not found with ID: " + id + " in study plan ID: " + studyPlanId));

        // Rule: cannot delete subject if other subjects in the study plan depend on it as a prerequisite
        List<Subject> dependents = subjectRepository.findByPrerequisitesContaining(subject);
        if (!dependents.isEmpty()) {
            String dependentCodes = dependents.stream().map(Subject::getCode).collect(Collectors.joining(", "));
            throw new BusinessRuleException("Cannot physically delete subject '" + subject.getCode() 
                    + "' because it is a prerequisite for: " + dependentCodes);
        }

        if (enrollmentRepository.existsBySubjectId(subject.getId())) {
            throw new BusinessRuleException("Subject cannot be physically deleted because it has enrollment history.");
        }

        subjectRepository.delete(subject);
    }

    /**
     * Épica 3: Gestión de asignaturas y prerrequisitos.
     * Agrega un prerrequisito a una asignatura verificando: no auto-referencia, máximo 3 prerrequisitos,
     * pertenencia al mismo plan de estudios y que el prerrequisito sea de un semestre anterior.
     */
    @Transactional
    public SubjectResponse addPrerequisite(Long studyPlanId, Long subjectId, Long prerequisiteId) {
        verifyStudyPlanExists(studyPlanId);
        Subject subject = subjectRepository.findByIdWithPrerequisites(subjectId)
                .filter(s -> s.getStudyPlan().getId().equals(studyPlanId))
                .orElseThrow(() -> new ResourceNotFoundException("Subject not found with ID: " + subjectId));

        if (subject.getId().equals(prerequisiteId)) {
            throw new BusinessRuleException("A subject cannot be a prerequisite of itself.");
        }

        if (subject.getPrerequisites().size() >= 3) {
            throw new BusinessRuleException("A subject cannot have more than 3 prerequisites.");
        }

        Subject prerequisite = subjectRepository.findById(prerequisiteId)
                .orElseThrow(() -> new ResourceNotFoundException("Prerequisite subject not found with ID: " + prerequisiteId));

        if (!prerequisite.getStudyPlan().getId().equals(studyPlanId)) {
            throw new BusinessRuleException("Prerequisite must belong to the same study plan.");
        }

        if (prerequisite.getSemester() >= subject.getSemester()) {
            throw new BusinessRuleException("Prerequisite '" + prerequisite.getCode() 
                    + "' (Semester " + prerequisite.getSemester() 
                    + ") must belong to a previous semester than subject semester (" + subject.getSemester() + ").");
        }

        subject.getPrerequisites().add(prerequisite);
        Subject updated = subjectRepository.save(subject);
        return mapToResponse(updated);
    }

    /**
     * Épica 3: Gestión de asignaturas y prerrequisitos.
     * Remueve un prerrequisito de una asignatura dentro del plan de estudios especificado.
     */
    @Transactional
    public SubjectResponse removePrerequisite(Long studyPlanId, Long subjectId, Long prerequisiteId) {
        verifyStudyPlanExists(studyPlanId);
        Subject subject = subjectRepository.findByIdWithPrerequisites(subjectId)
                .filter(s -> s.getStudyPlan().getId().equals(studyPlanId))
                .orElseThrow(() -> new ResourceNotFoundException("Subject not found with ID: " + subjectId));

        subject.getPrerequisites().removeIf(p -> p.getId().equals(prerequisiteId));
        Subject updated = subjectRepository.save(subject);
        return mapToResponse(updated);
    }

    /**
     * Épica 3: Gestión de asignaturas y prerrequisitos.
     * Verifica que las horas semanales de Teoría, Ejercicios y Laboratorio no sean negativas
     * y que su suma total sea estrictamente inferior a 8 horas.
     */
    private void validateWeeklyHours(Integer theory, Integer exercise, Integer lab) {
        if (theory == null || exercise == null || lab == null) {
            throw new BusinessRuleException("Theory, exercise, and lab hours must not be null.");
        }
        if (theory < 0 || exercise < 0 || lab < 0) {
            throw new BusinessRuleException("Weekly theory, exercise, and lab hours cannot be negative.");
        }
        int total = theory + exercise + lab;
        if (total >= 8) {
            throw new BusinessRuleException("Total weekly hours (T + E + L) must be strictly less than 8 hours. Provided total: " + total);
        }
    }

    /**
     * Épica 3: Gestión de asignaturas y prerrequisitos.
     * Verifica que el valor de créditos SCT sea mayor a 0 y menor o igual a 7.
     */
    private void validateSct(Integer sct) {
        if (sct == null || sct <= 0 || sct > 7) {
            throw new BusinessRuleException("SCT credits must be greater than 0 and less than or equal to 7.");
        }
    }

    /**
     * Épica 3: Gestión de asignaturas y prerrequisitos.
     * Verifica que el semestre de la asignatura esté entre 1 y 4.
     */
    private void validateSemester(Integer semester) {
        if (semester == null || semester < 1 || semester > 4) {
            throw new BusinessRuleException("Semester must be between 1 and 4.");
        }
    }

    /**
     * Épica 3: Gestión de asignaturas y prerrequisitos.
     * Resuelve prerrequisitos por ID o código y verifica que no excedan el máximo de 3,
     * que no haya auto-referencia y que cumplan las reglas del mismo plan y semestre anterior.
     */
    private Set<Subject> resolvePrerequisites(
            Long studyPlanId,
            Long currentSubjectId,
            Integer subjectSemester,
            List<Long> prerequisiteIds,
            List<String> prerequisiteCodes) {

        Set<Subject> prerequisites = new HashSet<>();
        Set<Long> resolvedIds = new HashSet<>();

        if (prerequisiteIds != null) {
            for (Long prereqId : prerequisiteIds) {
                if (prereqId == null) continue;
                if (currentSubjectId != null && prereqId.equals(currentSubjectId)) {
                    throw new BusinessRuleException("A subject cannot be a prerequisite of itself.");
                }
                Subject prereq = subjectRepository.findById(prereqId)
                        .orElseThrow(() -> new ResourceNotFoundException("Prerequisite not found with ID: " + prereqId));
                validatePrerequisiteProperties(prereq, studyPlanId, subjectSemester);
                prerequisites.add(prereq);
                resolvedIds.add(prereq.getId());
            }
        }

        if (prerequisiteCodes != null) {
            for (String code : prerequisiteCodes) {
                if (code == null || code.trim().isEmpty()) continue;
                String normalized = code.trim().toUpperCase();
                Subject prereq = subjectRepository.findByCodeAndStudyPlanId(normalized, studyPlanId)
                        .orElseThrow(() -> new ResourceNotFoundException("Prerequisite not found with code: " + normalized + " in study plan ID: " + studyPlanId));

                if (currentSubjectId != null && prereq.getId().equals(currentSubjectId)) {
                    throw new BusinessRuleException("A subject cannot be a prerequisite of itself.");
                }

                if (!resolvedIds.contains(prereq.getId())) {
                    validatePrerequisiteProperties(prereq, studyPlanId, subjectSemester);
                    prerequisites.add(prereq);
                    resolvedIds.add(prereq.getId());
                }
            }
        }

        if (prerequisites.size() > 3) {
            throw new BusinessRuleException("A subject cannot have more than 3 prerequisites. Provided: " + prerequisites.size());
        }

        return prerequisites;
    }

    private void validatePrerequisiteProperties(Subject prereq, Long expectedStudyPlanId, Integer targetSemester) {
        if (!prereq.getStudyPlan().getId().equals(expectedStudyPlanId)) {
            throw new BusinessRuleException("Prerequisite '" + prereq.getCode() + "' belongs to a different study plan.");
        }
        if (prereq.getSemester() >= targetSemester) {
            throw new BusinessRuleException("Prerequisite '" + prereq.getCode() 
                    + "' (Semester " + prereq.getSemester() 
                    + ") must belong to a previous semester than subject semester (" + targetSemester + ").");
        }
    }

    private void verifyStudyPlanExists(Long studyPlanId) {
        if (!studyPlanRepository.existsById(studyPlanId)) {
            throw new ResourceNotFoundException("Study plan not found with ID: " + studyPlanId);
        }
    }

    public SubjectResponse mapToResponse(Subject subject) {
        List<SubjectSummaryResponse> prereqResponses = (subject.getPrerequisites() != null)
                ? subject.getPrerequisites().stream()
                        .sorted(Comparator.comparing(Subject::getSemester).thenComparing(Subject::getCode))
                        .map(p -> SubjectSummaryResponse.builder()
                                .id(p.getId())
                                .code(p.getCode())
                                .name(p.getName())
                                .semester(p.getSemester())
                                .tel(p.getTelFormatted())
                                .creditsSct(p.getCreditsSct())
                                .build())
                        .collect(Collectors.toList())
                : Collections.emptyList();

        return SubjectResponse.builder()
                .id(subject.getId())
                .code(subject.getCode())
                .name(subject.getName())
                .semester(subject.getSemester())
                .hoursTheory(subject.getHoursTheory())
                .hoursExercise(subject.getHoursExercise())
                .hoursLab(subject.getHoursLab())
                .tel(subject.getTelFormatted())
                .totalWeeklyHours(subject.getTotalWeeklyHours())
                .creditsSct(subject.getCreditsSct())
                .studyPlanId(subject.getStudyPlan().getId())
                .studyPlanCode(subject.getStudyPlan().getCode())
                .studyPlanName(subject.getStudyPlan().getName())
                .prerequisites(prereqResponses)
                .build();
    }
}

