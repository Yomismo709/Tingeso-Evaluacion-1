# Documentación Técnica y de Arquitectura — SIGA IPT

Este documento explica en detalle cómo está estructurada y cómo funciona cada parte de la aplicación web **SIGA IPT (Sistema Integrado de Gestión Académica)**, abarcando la arquitectura por capas del backend, el frontend en React, la autenticación/autorización con **Keycloak**, la infraestructura con **Docker y Nginx**, y el pipeline de **CI/CD**.

---

## 1. Visión General del Proyecto (Monorepo)

El proyecto sigue un enfoque de **monorepo**, lo que significa que el backend, el frontend, la configuración de Keycloak, los archivos de Docker y los flujos de despliegue conviven en un único repositorio:

```text
demo/
├── src/main/java/com/example/demo/   # Backend (Java 21 + Spring Boot 4.1.1)
├── src/main/resources/               # application.properties e import.sql
├── src/test/                         # Pruebas unitarias y de integración
├── frontend/                         # Frontend (React 19 + Vite 8 + Tailwind CSS)
├── keycloak/                         # Exportación del realm de Keycloak (realm-siga-ipt.json)
├── .github/workflows/ci-cd.yml       # Pipeline de Integración y Entrega Continua
├── Dockerfile                        # Construcción de imagen Docker del Backend
├── docker-compose.yml                # Orquestación de todos los contenedores
├── nginx.conf                        # Balanceador de carga para las réplicas del Backend
├── .env / .env.example               # Variables de entorno sensibles (credenciales)
└── pom.xml                           # Dependencias Maven y configuración de JaCoCo
```

---

## 2. Arquitectura por Capas del Backend (Spring Boot)

El backend implementa una **arquitectura monolítica por capas**, donde cada paquete dentro de `src/main/java/com/example/demo/` tiene una única responsabilidad bien definida. Las dependencias fluyen en una sola dirección (de arriba hacia abajo):

```text
Cliente (Frontend / Swagger)
        │  HTTP + JSON + JWT
        ▼
  [ controller ]  ◄──► [ dto ] (Contratos de entrada/salida)
        │
        ▼
  [  service   ]  ◄──► [ security ] (Reglas de propiedad por RUN)
        │
        ▼
  [ repository ]  ◄──► [ model ] (Entidades JPA / Tablas SQL)
        │
        ▼
   PostgreSQL
```

### 2.1 Capa `controller` (`src/main/java/com/example/demo/controller/`)
* **Qué representa**: Es la puerta de entrada HTTP de la aplicación (API REST). Expone los endpoints (`/api/careers`, `/api/students`, `/api/academic-periods`, etc.) y recibe las peticiones de los clientes.
* **Qué hace**:
  * Mapea rutas y verbos HTTP (`@GetMapping`, `@PostMapping`, `@PutMapping`, `@PatchMapping`, `@DeleteMapping`).
  * Valida automáticamente la estructura de los datos de entrada con `@Valid`.
  * Verifica la propiedad del recurso llamando a `StudentAuthorization` o `TeacherAuthorization` cuando corresponde.
  * Delega la ejecución al `Service` y devuelve el código de estado HTTP apropiado (`200 OK`, `201 Created`, `204 No Content`).
* **Ventajas**:
  * Mantiene el protocolo HTTP completamente desacoplado de la lógica de negocio. Si mañana se quisiera exponer otra interfaz (por ejemplo GraphQL o mensajería), los servicios no necesitarían cambios.
  * Facilita la documentación automática con OpenAPI/Swagger (`@Tag`, `@Operation`).

### 2.2 Capa `dto` (`src/main/java/com/example/demo/dto/`)
* **Qué representa**: *Data Transfer Objects*. Son objetos simples que definen el contrato exacto de los JSON que entran (`*Request`, ej. `StudentCreateRequest`) y salen (`*Response`, ej. `EnrollmentResponse`) de la API.
* **Qué hace**:
  * Contiene anotaciones de validación de formato (`@NotBlank`, `@Email`, `@Min`, `@Max`, `@Size`).
  * Aplana o selecciona únicamente los campos que el cliente necesita ver.
* **Ventajas**:
  * **Seguridad**: Evita exponer la estructura interna de la base de datos o aceptar campos que el usuario no debería poder modificar (ataques de *Mass Assignment*).
  * **Estabilidad**: Permite refactorizar las tablas/entidades internas sin romper el contrato con el frontend.
  * **Prevención de errores**: Evita ciclos infinitos de serialización JSON (por ejemplo, una `Career` que lista `StudyPlan` que a su vez apunta a `Career`) y problemas de carga perezosa (`LazyInitializationException`) de Hibernate.

### 2.3 Capa `service` (`src/main/java/com/example/demo/service/`)
* **Qué representa**: El núcleo y cerebro del sistema. Aquí reside el **100% de la lógica de negocio** y las reglas del dominio académico de SIGA IPT.
* **Qué hace**:
  * Gestiona transacciones de base de datos mediante `@Transactional`.
  * Aplica reglas complejas (ej. en `EnrollmentService`: validar mínimo 3 y máximo 6 asignaturas, verificar cupos, detectar topes horarios, exigir prerrequisitos aprobados; en `AcademicPeriodService`: cerrar el período consolidando notas y pasando alumnos a `GRADUATED` o `EXPELLED`; en `SubjectService`: validar suma de horas TEL < 8).
  * Orquesta llamadas entre múltiples repositorios y transforma `Model` $\leftrightarrow$ `DTO`.
* **Ventajas**:
  * **Testabilidad**: Al estar aislada del servidor web, puede probarse con pruebas unitarias rápidas usando Mockito (`*ServiceTest.java`), logrando coberturas superiores al 90% medidas por JaCoCo.
  * **Reutilización y consistencia**: Cualquier controlador o proceso que necesite ejecutar una operación pasa por las mismas validaciones de negocio.

### 2.4 Capa `repository` (`src/main/java/com/example/demo/repository/`)
* **Qué representa**: La capa de acceso a datos (patrón *Repository* con **Spring Data JPA**).
* **Qué hace**:
  * Son interfaces que extienden `JpaRepository<Entidad, Long>`. Spring genera automáticamente en tiempo de ejecución las consultas CRUD y las consultas derivadas por nombre de método (ej. `findByRun`, `existsByCodeAndStudyPlanId`) o mediante `@Query` JPQL.
* **Ventajas**:
  * Elimina casi por completo el código SQL repetitivo (*boilerplate*).
  * Permite cambiar el motor de base de datos fácilmente (por ejemplo, el sistema corre sobre **PostgreSQL** en producción y sobre **H2 en memoria** durante los tests automáticos sin cambiar una sola línea de repositorio).

### 2.5 Capa `model` (`src/main/java/com/example/demo/model/`)
* **Qué representa**: Las entidades del dominio y el mapeo objeto-relacional (ORM con JPA/Hibernate). Cada clase `@Entity` corresponde a una tabla en PostgreSQL (`students`, `teachers`, `careers`, `study_plans`, `subjects`, `sections`, `academic_periods`, `enrollments`, `student_matriculations`) junto con sus `enum` de estado (`StudentStatus`, `CareerStatus`, `PlanStatus`, etc.).
* **Qué hace**:
  * Define columnas, restricciones de unicidad (`@UniqueConstraint`), llaves foráneas (`@ManyToOne`, `@ManyToMany`) y pequeños métodos propios de la entidad (como `getTotalWeeklyHours()` en `Subject` o `overlapsWith()` en `ScheduleBlock`).
* **Ventajas**:
  * Centraliza la estructura relacional y garantiza integridad referencial a nivel de base de datos.

### 2.6 Capa `exception` (`src/main/java/com/example/demo/exception/`)
* **Qué representa**: Manejo centralizado de errores mediante `@RestControllerAdvice` (`GlobalExceptionHandler`).
* **Qué hace**:
  * Intercepta excepciones de negocio y seguridad lanzadas desde cualquier capa y las traduce a una respuesta JSON uniforme (`ErrorResponse`) con el código HTTP correcto:
    * `ResourceNotFoundException` $\rightarrow$ `404 Not Found`
    * `DuplicateResourceException` $\rightarrow$ `409 Conflict`
    * `BusinessRuleException` / `MethodArgumentNotValidException` $\rightarrow$ `400 Bad Request`
    * `AccessDeniedException` $\rightarrow$ `403 Forbidden`
* **Ventajas**:
  * Evita bloques `try-catch` repetidos en todos los controladores y entrega mensajes de error predecibles y claros para el frontend.

### 2.7 Capas `config` y `security` (`config/` y `security/`)
* **`config/`**:
  * `OpenApiConfig.java`: Configura Swagger UI (`/swagger-ui.html`) con soporte para enviar tokens Bearer JWT.
  * `SecurityConfig.java`: Configura la cadena de filtros de Spring Security, políticas CORS, sesiones `STATELESS` y el conversor de tokens de Keycloak.
* **`security/`**:
  * `StudentAuthorization.java` y `TeacherAuthorization.java`: Implementan **autorización basada en propiedad del recurso** (evitan que un estudiante consulte o modifique las inscripciones de otro estudiante cambiando el ID en la URL, o que un docente ponga notas en una sección que no le pertenece).

---

## 3. Cómo Funciona la Seguridad y Keycloak (IAM)

El sistema delega completamente la autenticación (login, contraseñas, emisión de tokens) a **Keycloak**. El backend **no almacena contraseñas**.

### 3.1 Configuración del Realm en Keycloak (`keycloak/realm-siga-ipt.json`)
Al iniciar el contenedor de Keycloak con `--import-realm`, se importa automáticamente:
* **Realm**: `siga-ipt`.
* **Roles del Realm**: `ADMIN`, `TEACHER`, `STUDENT`.
* **Cliente Frontend**: `siga-ipt-frontend` configurado como **cliente público** (`publicClient: true`) usando el flujo estándar **Authorization Code with PKCE (`S256`)**, que es el estándar seguro recomendado para aplicaciones SPA en navegador.
* **Identidad del usuario**: Por convención del proyecto (documentada en `KEYCLOAK.md`), el `username` en Keycloak debe coincidir con el **RUN** del estudiante o docente en la base de datos.

### 3.2 Flujo en el Frontend (`frontend/src/keycloak.js`, `axiosConfig.js`, `App.jsx`)
1. **Inicialización**: `keycloak.js` configura el cliente apuntando a la ruta relativa `url: '/auth'` (lo que funciona tanto en `localhost` como detrás de un dominio HTTPS sin cambiar código).
2. **Inyección del Token**: `axiosConfig.js` define una instancia de Axios con `baseURL: '/api'` y un **interceptor de peticiones** que adjunta automáticamente en cada llamada el header:
   ```text
   Authorization: Bearer <keycloak.token>
   ```
3. **Control de Vistas**: En `App.jsx`, la función `hasRole(role)` lee `keycloak.tokenParsed?.realm_access?.roles` para mostrar únicamente las opciones del menú lateral correspondientes al rol (`STUDENT`, `ADMIN` o `TEACHER`).

### 3.3 Validación en el Backend (`SecurityConfig.java` + `application.properties`)
El backend actúa como un **OAuth2 Resource Server** sin estado (`SessionCreationPolicy.STATELESS`):
1. **Validación de firma y emisor (JWT)**:
   * `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_JWK_SET_URI` indica de dónde descargar las llaves públicas de Keycloak para verificar criptográficamente que el token no fue alterado. En Docker apunta a la red interna (`http://keycloak:8080/auth/realms/siga-ipt/protocol/openid-connect/certs`).
   * `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI` valida que el campo `iss` dentro del JWT coincida con la URL pública con la que el usuario inició sesión (ej. `https://tingesosigaipt.duckdns.org/auth/realms/siga-ipt` en producción o `http://localhost:8081/realms/siga-ipt` en local).
2. **Extracción de Roles (`jwtAuthenticationConverter`)**:
   * Toma el claim `preferred_username` como nombre principal del usuario autenticado (su RUN).
   * Lee `realm_access.roles` del JWT, filtra solo los roles de la aplicación (`ADMIN`, `TEACHER`, `STUDENT`) y los convierte en `SimpleGrantedAuthority` con prefijo `ROLE_` (`ROLE_ADMIN`, `ROLE_TEACHER`, `ROLE_STUDENT`).
3. **Reglas de Acceso por Endpoint y Propiedad**:
   * Primero, `SecurityConfig` valida el rol requerido por URL y método HTTP (ej. `POST /api/academic-periods/*/close` solo `ROLE_ADMIN`; `PUT .../grade` solo `TEACHER` o `ADMIN`).
   * Luego, el controlador invoca `studentAuthorization.requireOwnerOrAdmin(...)` o `teacherAuthorization.requireOwnerOrAdmin(...)`, comparando el `preferred_username` (RUN) del token contra el dueño real del registro en PostgreSQL.

---

## 4. Cómo Funciona el Frontend (`frontend/`)

Desarrollado con **React 19**, **Vite** y **Tailwind CSS**:
* `src/main.jsx` y `src/keycloak.js`: Arrancan la sesión de Keycloak antes de renderizar la aplicación.
* `src/App.jsx`: Define la estructura visual (barra lateral + cabecera con usuario y botón de cierre de sesión) y el enrutamiento con `react-router-dom`.
* `src/components/`: Componentes funcionales con Hooks encargados de cada módulo:
  * **Estudiante**: `StudentProfile.jsx`, `EnrollmentPanel.jsx`, `StudentSchedulePanel.jsx`, `StudentCurriculum.jsx`.
  * **Docente**: `TeacherPanel.jsx` (gestión de calificaciones finales).
  * **Administrador**: `DataSetupPanel.jsx` (registros base), `AdminPanel.jsx` (períodos académicos, oferta y cierre), `MatriculationPanel.jsx` (matrícula por período).

---

## 5. Infraestructura con Docker, Nginx y CI/CD

### 5.1 Construcción de Imágenes (`Dockerfile` y `frontend/Dockerfile`)
Ambos utilizan **Multi-stage builds** para generar imágenes de producción ligeras y seguras:
1. **Backend (`Dockerfile`)**:
   * *Etapa 1 (`eclipse-temurin:21-jdk-alpine`)*: Descarga dependencias Maven y compila el `.jar` (`./mvnw clean package -DskipTests`).
   * *Etapa 2 (`eclipse-temurin:21-jre-alpine`)*: Copia únicamente el `.jar` compilado a una imagen sin compilador ni código fuente, exponiendo el puerto `8080`.
2. **Frontend (`frontend/Dockerfile`)**:
   * *Etapa 1 (`node:20-alpine`)*: Instala dependencias (`npm install`) y compila la aplicación estática en `/app/dist` (`npm run build`).
   * *Etapa 2 (`nginx:alpine`)*: Sirve los archivos compilados con Nginx usando la configuración personalizada `frontend/nginx-frontend.conf`.

### 5.2 Topología de Red y Enrutamiento (`docker-compose.yml` + Nginx)

El archivo `docker-compose.yml` levanta 5 servicios interconectados en la red interna de Docker, leyendo las credenciales desde `.env`:

```text
                  Navegador del Usuario
                           │
                     Puerto 80 (HTTP)
                           ▼
            ┌─────────────────────────────┐
            │   frontend (nginx:alpine)   │  (frontend/nginx-frontend.conf)
            └──────┬───────────────┬──────┘
                   │               │
       /auth/*     │               │  /api/*
                   ▼               ▼
      ┌──────────────────┐   ┌───────────────────────────┐
      │     keycloak     │   │  nginx (Load Balancer)    │  (nginx.conf)
      │ (Puerto 8080 int)│   └─────────────┬─────────────┘
      └────────┬─────────┘                 │ Round-Robin DNS ('backend:8080')
               │                           ▼
               │             ┌───────────────────────────┐
               │             │  backend (3 réplicas)     │
               │             │  Spring Boot :8080 (x3)   │
               │             └─────────────┬─────────────┘
               │                           │
               └─────────────┬─────────────┘
                             ▼
               ┌───────────────────────────┐
               │   postgres (16-alpine)    │
               │ Volumen: postgres_data    │
               └───────────────────────────┘
```

* **`frontend/nginx-frontend.conf`** (Puerta de entrada unificada en el puerto `80`):
  * `/` $\rightarrow$ Sirve la SPA de React (`try_files $uri $uri/ /index.html` para que React Router funcione al recargar páginas).
  * `/api/` $\rightarrow$ Reenvía las peticiones hacia el servicio balanceador `http://nginx:80`.
  * `/auth/` $\rightarrow$ Reenvía el tráfico de autenticación hacia `http://keycloak:8080` preservando headers `X-Forwarded-*` (por eso Keycloak tiene `KC_HTTP_RELATIVE_PATH: /auth` y `KC_PROXY_HEADERS: xforwarded`).
  * **Ventaja clave**: Al servir frontend, API (`/api/`) y Keycloak (`/auth/`) bajo el mismo origen y puerto, se evitan problemas de CORS y configuración rígida de dominios.
* **`nginx.conf`** (Balanceador de carga del backend):
  * Define `upstream backend_servers { server backend:8080; }`. Como el servicio `backend` en `docker-compose.yml` tiene `deploy.replicas: 3`, el DNS interno de Docker resuelve `backend` a las 3 instancias, y Nginx distribuye la carga entre ellas. También expone el puerto `8080` en el host para acceso directo/pruebas.
* **`postgres` y volumen `postgres_data`**:
  * Almacena tanto las tablas académicas de SIGA IPT como las tablas internas de Keycloak (`KC_DB: postgres`), persistiendo los datos en el volumen Docker `postgres_data` aunque los contenedores se detengan o recreen.

### 5.3 Pipeline de CI/CD (`.github/workflows/ci-cd.yml`)
Se ejecuta automáticamente en cada `push` a `main` o `master` con dos trabajos dependientes:
1. **`test-backend`**:
   * Configura Java 21 (Temurin) y ejecuta `./mvnw clean verify`.
   * Esto corre todas las pruebas unitarias, de integración y la validación de **JaCoCo** configurada en `pom.xml` (exige al menos **90% de cobertura de líneas** en `com/example/demo/service/*`).
2. **`build-and-publish`** (`needs: test-backend`):
   * Solo se ejecuta si las pruebas y el umbral de cobertura pasan.
   * Inicia sesión en Docker Hub usando los secretos `DOCKER_USERNAME` y `DOCKER_PASSWORD`.
   * Construye y publica las imágenes `${DOCKER_USERNAME}/siga-ipt-backend:latest` y `${DOCKER_USERNAME}/siga-ipt-frontend:latest` listas para ser descargadas y levantadas en el servidor mediante `docker compose up -d`.

