GRANT CREATE, DROP, SELECT, INSERT, UPDATE, DELETE
    ON `stock\_lock\_lab\_%`.* TO 'stock_lab'@'%';
GRANT SELECT ON performance_schema.data_lock_waits TO 'stock_lab'@'%';
GRANT SELECT ON performance_schema.threads TO 'stock_lab'@'%';
