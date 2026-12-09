-- type is narrowed so the alias key, at 4 bytes per utf8mb4 character, fits the 3072-byte index
-- limit.
alter table os_shared_data_objects
    modify column type varchar(32) not null,
    rename column shared_as_table to shared_as_name,
    drop index uk_shared_objects_alias,
    add constraint uk_shared_objects_alias
        unique (share_id, type, shared_as_schema, shared_as_name),
    drop index uk_shared_objects_source,
    add constraint uk_shared_objects_source unique (share_id, type, full_name);
