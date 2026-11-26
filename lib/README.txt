Copy these jars from the lib.zip you sent into THIS folder (nothing else):

  com.ibm.mq.jar                  (9.3.0.5 - the all-in-one MQ client)
  bcprov-jdk15to18.jar            (only needed for TLS to MQ, harmless otherwise)
  bcpkix-jdk15to18.jar
  bcutil-jdk15to18.jar
  org.json.jar

And ADD the Oracle JDBC driver, which was not in lib.zip:

  ojdbc8.jar  (or ojdbc11.jar)    from <ORACLE_HOME>\jdbc\lib on any machine with the Oracle client/database,
                                  or download from Oracle (Maven: com.oracle.database.jdbc:ojdbc8).
                                  Either works with Oracle 19c and Java 17.

DO NOT copy / use these (they are in your lib.zip, but they are old MQ 5.3 / 6.0 classes that clash with 9.3):
  com.ibm.mq_2012.jar, com.ibm.mq_old.jar, com.ibm.mqjms.jar, MQFile.jar, Copy of MQFile.jar, connector.jar ...
