/**
 * The {@code sftp} adapter: {@link dev.rail8.components.sftp.SftpAdapter} — an input that reads a directory of an SFTP server
 * in rounds on the Apache MINA SSHD client, and deletes or moves a file only after the flow's answer (the durable save is the
 * flow's); it sends nothing. Depends on rail8-api and MINA SSHD only.
 *
 * @since 0.1
 */
package dev.rail8.components.sftp;
