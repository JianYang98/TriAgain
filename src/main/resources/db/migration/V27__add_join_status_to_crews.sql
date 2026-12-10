-- 크루 가입 상태: OPEN(가입 받음) / CLOSED(크루장이 닫음, 정원이 찬 뒤 아직 다시 열지 않음, 또는 크루 종료)
ALTER TABLE crews ADD COLUMN join_status VARCHAR(10) NOT NULL DEFAULT 'OPEN';

-- 이미 꽉 찬 크루와 종료된 크루는 닫는다. 정원이 차면·종료되면 CLOSED라는 규칙을 기존 행에도 맞춘다.
UPDATE crews SET join_status = 'CLOSED' WHERE current_members >= max_members OR status = 'COMPLETED';
