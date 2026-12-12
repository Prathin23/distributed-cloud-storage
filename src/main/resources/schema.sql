create table if not exists uploads(
 id uuid primary key, name text not null, bytes bigint not null, created timestamptz default now(),
 version bigint unique, finished timestamptz);
create sequence if not exists versions;
create table if not exists parts(
 upload uuid references uploads(id), idx int not null, hash text not null, bytes int not null,
 primary key(upload,idx));
create index if not exists hashes on parts(hash);
