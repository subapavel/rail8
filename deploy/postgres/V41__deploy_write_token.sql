-- Each write of the record per package sets a token of its own, drawn by the server, in the transaction that raises the
-- pool's generation. A writer whose COMMIT was answered with an error reads the token back: finding its own is proof that its
-- transaction committed, which the status of its transaction id is not, as an id can be given again after a crash.
alter table deploy_pool add column write_token uuid;
