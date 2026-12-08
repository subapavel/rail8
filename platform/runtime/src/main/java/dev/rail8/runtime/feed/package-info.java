/**
 * The feed: carries the rows of insert-only Postgres tables to ClickHouse behind the message's path. A stream's rows are read in
 * the order of the transactions that inserted them and inserted into one ClickHouse table; one number a stream in Postgres says
 * that every committed row at or below it is in ClickHouse. Nothing on a message's thread calls this package.
 */
package dev.rail8.runtime.feed;
