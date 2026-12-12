INSERT INTO agent_conversation(session_id,user_id,title) VALUES ('s','u','test'), ('b','u','test'),('c','v','test');
INSERT INTO turn(turn_id,session_id,user_id,user_message,request_id,status,answer)
VALUES ('t1','s','u','你好','A','SUCCEEDED','ok'),('t2','s','u','重复',NULL,'FAILED',NULL),
       ('t3','s','u','重复',NULL,'INTERRUPTED',NULL),('t4','c','v','other','A','SUCCEEDED','ok');
INSERT INTO agent_question_request VALUES
('u','A','s',SHA2('你好',256)), ('u','a','s',SHA2('重复',256)),
('u','lost','s',SHA2('no turn',256)), ('u','deleted','gone',SHA2('deleted',256));
