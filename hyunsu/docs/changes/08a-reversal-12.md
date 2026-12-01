# 레슨 8a · 정리 로컬 DB 이름 있는 볼륨

- 범위: `compose.yaml`에 이름 있는 볼륨 `pgdata`. 설정만 바꾼다(코드·테스트 변화 없음)
- 상태: 커밋 전

---

## 무슨 일이 있었나

②-b 이후 처음 `bootRun`을 했더니 Flyway 로그가 `Schema history table … does not exist yet`, `<< Empty Schema >>`였다. `down -v`를 하지 않았는데 빈 DB로 새로 시작했다. `compose.yaml`이 데이터 볼륨을 정하지 않아 postgres 이미지가 만드는 이름 없는(익명) 볼륨을 썼고, ②-b에서 포트·healthcheck·라벨을 바꿔 컨테이너가 다시 만들어지며 새 익명 볼륨이 붙은 것으로 본다(어느 단계에서 바뀌었는지는 확인 안 함). 어디에도 붙지 않은 익명 볼륨이 5개 남아 있다. 지우지 않았다(`docker volume prune`으로 직접 정리).

## 수정

- 이름 있는 볼륨 `pgdata`를 붙인다. 컨테이너를 다시 만들어도 같은 볼륨을 쓴다. 지우려면 `docker compose down -v`.
- **함정(확인):** PostgreSQL 18 이미지는 `PGDATA=/var/lib/postgresql/18/docker`, 볼륨 지점이 `/var/lib/postgresql`이다(`docker image inspect postgres:18-alpine`). 흔히 쓰는 `/var/lib/postgresql/data`(17까지의 위치)에 붙이면 실제 데이터는 그 아래가 아니라 익명 볼륨에 담겨 같은 문제가 남는다. 그래서 `/var/lib/postgresql`에 붙인다(메이저 버전 폴더째 담겨 나중에 `pg_upgrade`로 올리기도 쉽다).

```diff
diff --git a/hyunsu/compose.yaml b/hyunsu/compose.yaml
index 319c4c1..cd798fc 100644
--- a/hyunsu/compose.yaml
+++ b/hyunsu/compose.yaml
@@ -14,6 +14,11 @@ services:
       # PGTZ 는 psql 세션용. 앱(JDBC)은 JVM 시간대를 쓴다
       PGTZ: UTC
     volumes:
+      # 이름 있는 볼륨이라 설정이 바뀌어 컨테이너를 다시 만들어도 같은 데이터를 쓴다. 이름이 없으면 이미지가 만드는 익명 볼륨이
+      # 붙어, 레슨 8a ②-b 에서 포트·healthcheck 를 바꿨을 때 빈 DB 로 새로 시작했다
+      # 함정: PostgreSQL 18 이미지는 데이터를 /var/lib/postgresql/18/docker 에 두고 볼륨 지점이 /var/lib/postgresql 이다
+      # (확인: docker image inspect). 17 까지의 /var/lib/postgresql/data 에 붙이면 데이터가 이 볼륨에 담기지 않는다
+      - pgdata:/var/lib/postgresql
       # 처음 만들 때(빈 볼륨)만 실행된다. 이미 있는 로컬 볼륨에는 계정이 생기지 않는다(docs/changes/08a-reversal-2.md 의 안내 참고)
       - ./docker/postgres/initdb:/docker-entrypoint-initdb.d:ro
     labels:
@@ -28,3 +33,6 @@ services:
     ports:
       # application.yml 이 이 포트로 접속해 고정한다. 5432 를 피해 다른 프로젝트 DB 와 덜 부딪히게 하고, 이 컴퓨터에서만 열어 둔다
       - '127.0.0.1:${POSTGRES_PORT:-55432}:5432'
+
+volumes:
+  pgdata:
```

## 검증

- `docker compose config -q`: 통과(설정 문법·변수)
- 적용: 지금 컨테이너는 익명 볼륨이라, 다음 `bootRun` 때 컨테이너가 다시 만들어지며 빈 `pgdata` 볼륨으로 새로 시작한다(확인용 계좌 `100-0000000001`은 옮겨지지 않는다). 그 뒤 컨테이너를 지우고 다시 만들어도 데이터가 남는지 확인한다

| 구분 | 내용 |
|---|---|
| ALTERNATIVE | 호스트 폴더 바인드(`./.data/postgres:/var/lib/postgresql`): 파일이 프로젝트 안에 보이지만 권한 문제가 잦고 `.gitignore`가 필요하다. 이름 있는 볼륨이 Docker 기본 관리라 단순하다 |
| KEEP | 테스트는 Testcontainers라 영향 없음 |
