-- Order: DDL (laboratory)
create table "orders" ("id" uuid primary key, "version" int8 not null, "status" text not null, "customer_id" uuid references "customer", "note" text, "created_at" timestamptz not null default now());
create table "order_line" ("id" uuid primary key, "order_id" uuid not null references "orders" on delete cascade, "position" int4 not null, "product_id" uuid references "product", "quantity" int4 not null, unique ("order_id", "position") deferrable initially immediate);

-- Order: load the roots
select json_build_array(r."id", r."version", r."status", r."customer_id", r."note", r."created_at")::text from "orders" r where r."id" = any($1::uuid[]);

-- Order: one load step of lines
select json_build_array(r."id", r."version",
  coalesce((select json_agg(json_build_array(c."id", c."product_id", c."quantity") order by c."position") from "order_line" c
            where c."order_id" = r."id"), '[]'::json))::text
from "orders" r where r."id" = any($1::uuid[]);

-- Order: insert a new aggregate
with i_root as (
  insert into "orders" ("id", "version", "status", "customer_id", "note")
  select x."id", 0, x."status", x."customer_id", x."note"
  from jsonb_to_recordset($1::jsonb) as x("id" uuid, "status" text, "customer_id" uuid, "note" text)
  returning "orders"."id", "orders"."version", "orders"."created_at"
), i_0 as (
  insert into "order_line" ("id", "product_id", "quantity", "order_id", "position")
  select x."id", x."product_id", x."quantity", g."id", x."position"
  from i_root g, jsonb_to_recordset($2::jsonb) as x("position" int4, "id" uuid, "product_id" uuid, "quantity" int4)
  returning 1
)
select error_on_null(case when true and (select count(*) from i_0) = jsonb_array_length($2::jsonb) then (select json_build_array(g."version", g."created_at") from i_root g) end)::text;

-- Order: save (update)
with guard as (
  update "orders" o set "version" = o."version" + 1,
    "status" = case when x.m ? 'status' then x."status" else o."status" end,
    "customer_id" = case when x.m ? 'customer_id' then x."customer_id" else o."customer_id" end,
    "note" = case when x.m ? 'note' then x."note" else o."note" end
  from jsonb_to_recordset($1::jsonb) as x("expected" int8, m jsonb, "id" uuid, "status" text, "customer_id" uuid, "note" text)
  where o."id" = x."id" and o."version" = x."expected"
  returning o."id", o."version", o."created_at"
), d_0 as (
  delete from "order_line" c using guard g, jsonb_array_elements_text($2::jsonb) d(id)
  where c."order_id" = g."id" and c."id" = d.id::uuid
  returning 1
), u_0 as (
  update "order_line" c set "position" = case when x.m ? 'position' then x."position" else c."position" end,
    "product_id" = case when x.m ? 'product_id' then x."product_id" else c."product_id" end,
    "quantity" = case when x.m ? 'quantity' then x."quantity" else c."quantity" end
  from guard g, jsonb_to_recordset($3::jsonb) as x(m jsonb, "position" int4, "id" uuid, "product_id" uuid, "quantity" int4)
  where c."order_id" = g."id" and c."id" = x."id"
  returning 1
), i_0 as (
  insert into "order_line" ("id", "product_id", "quantity", "order_id", "position")
  select x."id", x."product_id", x."quantity", g."id", x."position"
  from guard g, jsonb_to_recordset($4::jsonb) as x("position" int4, "id" uuid, "product_id" uuid, "quantity" int4)
  returning 1
)
select case when not exists (select 1 from guard) then null
  else error_on_null(case when true
    and (select count(*) from d_0) = jsonb_array_length($2::jsonb)
    and (select count(*) from u_0) = jsonb_array_length($3::jsonb)
    and (select count(*) from i_0) = jsonb_array_length($4::jsonb)
    then (select json_build_array(g."version", g."created_at") from guard g) end)::text end;

-- Order: delete
delete from "orders" where "id" = $1::uuid and "version" = $2::int8 returning "id"::text;

-- Product: DDL (laboratory)
create table "product" ("id" uuid primary key, "version" int8 not null, "name" text not null, "price" numeric not null, "manufacturer_id" uuid references "manufacturer");

-- Product: load the roots
select json_build_array(r."id", r."version", r."name", r."price", r."manufacturer_id")::text from "product" r where r."id" = any($1::uuid[]);

-- Product: insert a new aggregate
with i_root as (
  insert into "product" ("id", "version", "name", "price", "manufacturer_id")
  select x."id", 0, x."name", x."price", x."manufacturer_id"
  from jsonb_to_recordset($1::jsonb) as x("id" uuid, "name" text, "price" numeric, "manufacturer_id" uuid)
  returning "product"."id", "product"."version"
)
select error_on_null(case when true then (select json_build_array(g."version") from i_root g) end)::text;

-- Product: save (update)
with guard as (
  update "product" o set "version" = o."version" + 1,
    "name" = case when x.m ? 'name' then x."name" else o."name" end,
    "price" = case when x.m ? 'price' then x."price" else o."price" end,
    "manufacturer_id" = case when x.m ? 'manufacturer_id' then x."manufacturer_id" else o."manufacturer_id" end
  from jsonb_to_recordset($1::jsonb) as x("expected" int8, m jsonb, "id" uuid, "name" text, "price" numeric, "manufacturer_id" uuid)
  where o."id" = x."id" and o."version" = x."expected"
  returning o."id", o."version"
)
select case when not exists (select 1 from guard) then null
  else error_on_null(case when true
    then (select json_build_array(g."version") from guard g) end)::text end;

-- Product: delete
delete from "product" where "id" = $1::uuid and "version" = $2::int8 returning "id"::text;

