/**
 * File locking compatible with Clipper / Harbour DBFNTX (record, append and table locks at the
 * standard lock offsets), so the driver can write while a Clipper or Harbour program has the
 * tables open.
 */
package com.dbf.jdbc.lock;
