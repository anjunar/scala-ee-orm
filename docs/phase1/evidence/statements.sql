-- Order: DDL (laboratory)
create table "orders" ("id" uuid primary key, "version" int8 not null, "status" text not null, "customer_id" uuid references "customer", "note" text, "created_at" timestamptz not null default now());
create table "order_line" ("id" uuid primary key, "order_id" uuid not null references "orders" on delete cascade, "position" int4 not null, "product_id" uuid references "product", "quantity" int4 not null, unique ("order_id", "position") deferrable initially immediate);
create table "discount" ("id" uuid primary key, "order_line_id" uuid not null references "order_line" on delete cascade, "code" text not null, "percent" int4 not null);
create index on "discount" ("order_line_id");
create table "shipment" ("id" uuid primary key, "order_id" uuid not null references "orders" on delete cascade, "carrier" text not null, unique ("order_id") deferrable initially immediate);
create table "parcel" ("id" uuid primary key, "shipment_id" uuid not null references "shipment" on delete cascade, "position" int4 not null, "weight" numeric not null, unique ("shipment_id", "position") deferrable initially immediate);

-- Order: load the roots
select json_build_array(r."id", r."version", r."status", r."customer_id", r."note", r."created_at", (select json_build_array(r_0."id", r_0."carrier") from "shipment" r_0 where r_0."order_id" = r."id"))::text from "orders" r where r."id" = any($1::uuid[]);

-- Order: one load step of Order.lines
select json_build_array(o0."id", o0."version",
  coalesce((select json_agg(json_build_array(c."id", c."product_id", c."quantity") order by c."position") from "order_line" c
            where c."order_id" = o0."id"), '[]'::json))::text
from "orders" o0 where o0."id" = any($1::uuid[]);

-- Order: one load step of OrderLine.discounts
select json_build_array(o0."id", o1."version",
  coalesce((select json_agg(json_build_array(c."id", c."code", c."percent") order by c."id") from "discount" c
            where c."order_line_id" = o0."id"), '[]'::json))::text
from "order_line" o0 join "orders" o1 on o0."order_id" = o1."id" where o0."id" = any($1::uuid[]);

-- Order: one load step of Shipment.parcels
select json_build_array(o0."id", o1."version",
  coalesce((select json_agg(json_build_array(c."id", c."weight") order by c."position") from "parcel" c
            where c."shipment_id" = o0."id"), '[]'::json))::text
from "shipment" o0 join "orders" o1 on o0."order_id" = o1."id" where o0."id" = any($1::uuid[]);

-- Order: insert a new aggregate
with i_root as (
  insert into "orders" ("id", "version", "status", "customer_id", "note")
  select x."id", 0, x."status", x."customer_id", x."note"
  from jsonb_to_recordset($1::jsonb) as x("id" uuid, "status" text, "customer_id" uuid, "note" text)
  returning "orders"."id", "orders"."version", "orders"."created_at"
), i_0 as (
  insert into "order_line" ("id", "product_id", "quantity", "order_id", "position")
  select x."id", x."product_id", x."quantity", x."__owner", x."position"
  from jsonb_to_recordset($2::jsonb) as x("position" int4, "__owner" uuid, "id" uuid, "product_id" uuid, "quantity" int4)
  where x."__owner" in (select g."id" from i_root g)
  returning "id"
), i_1 as (
  insert into "discount" ("id", "code", "percent", "order_line_id")
  select x."id", x."code", x."percent", x."__owner"
  from jsonb_to_recordset($3::jsonb) as x("__owner" uuid, "id" uuid, "code" text, "percent" int4)
  where x."__owner" in (select n."id" from i_0 n)
  returning "id"
), i_2 as (
  insert into "shipment" ("id", "carrier", "order_id")
  select x."id", x."carrier", x."__owner"
  from jsonb_to_recordset($4::jsonb) as x("__owner" uuid, "id" uuid, "carrier" text)
  where x."__owner" in (select g."id" from i_root g)
  returning "id"
), i_3 as (
  insert into "parcel" ("id", "weight", "shipment_id", "position")
  select x."id", x."weight", x."__owner", x."position"
  from jsonb_to_recordset($5::jsonb) as x("position" int4, "__owner" uuid, "id" uuid, "weight" numeric)
  where x."__owner" in (select n."id" from i_2 n)
  returning "id"
)
select error_on_null(case when true and (select count(*) from i_0) = jsonb_array_length($2::jsonb) and (select count(*) from i_1) = jsonb_array_length($3::jsonb) and (select count(*) from i_2) = jsonb_array_length($4::jsonb) and (select count(*) from i_3) = jsonb_array_length($5::jsonb) then (select json_agg(json_build_array(g."id", g."version", g."created_at")) from i_root g) end)::text;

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
  delete from "order_line" c using jsonb_to_recordset($2::jsonb) as d("id" uuid, "__owner" uuid)
  where c."id" = d."id" and c."order_id" = d."__owner" and d."__owner" in (select g."id" from guard g)
  returning 1
), u_0 as (
  update "order_line" c set "position" = case when x.m ? 'position' then x."position" else c."position" end,
    "product_id" = case when x.m ? 'product_id' then x."product_id" else c."product_id" end,
    "quantity" = case when x.m ? 'quantity' then x."quantity" else c."quantity" end
  from jsonb_to_recordset($3::jsonb) as x(m jsonb, "position" int4, "__owner" uuid, "id" uuid, "product_id" uuid, "quantity" int4)
  where c."id" = x."id" and c."order_id" = x."__owner" and x."__owner" in (select g."id" from guard g)
  returning 1
), i_0 as (
  insert into "order_line" ("id", "product_id", "quantity", "order_id", "position")
  select x."id", x."product_id", x."quantity", x."__owner", x."position"
  from jsonb_to_recordset($4::jsonb) as x("position" int4, "__owner" uuid, "id" uuid, "product_id" uuid, "quantity" int4)
  where x."__owner" in (select g."id" from guard g)
  returning "id"
), d_1 as (
  delete from "discount" c using jsonb_to_recordset($5::jsonb) as d("id" uuid, "__owner" uuid)
  where c."id" = d."id" and c."order_line_id" = d."__owner" and d."__owner" in (select o."id" from "order_line" o where o."order_id" in (select g."id" from guard g))
  returning 1
), u_1 as (
  update "discount" c set "code" = case when x.m ? 'code' then x."code" else c."code" end,
    "percent" = case when x.m ? 'percent' then x."percent" else c."percent" end
  from jsonb_to_recordset($6::jsonb) as x(m jsonb, "__owner" uuid, "id" uuid, "code" text, "percent" int4)
  where c."id" = x."id" and c."order_line_id" = x."__owner" and x."__owner" in (select o."id" from "order_line" o where o."order_id" in (select g."id" from guard g))
  returning 1
), i_1 as (
  insert into "discount" ("id", "code", "percent", "order_line_id")
  select x."id", x."code", x."percent", x."__owner"
  from jsonb_to_recordset($7::jsonb) as x("__owner" uuid, "id" uuid, "code" text, "percent" int4)
  where x."__owner" in (select o."id" from "order_line" o where o."order_id" in (select g."id" from guard g) union all select n."id" from i_0 n)
  returning "id"
), d_2 as (
  delete from "shipment" c using jsonb_to_recordset($8::jsonb) as d("id" uuid, "__owner" uuid)
  where c."id" = d."id" and c."order_id" = d."__owner" and d."__owner" in (select g."id" from guard g)
  returning 1
), u_2 as (
  update "shipment" c set "carrier" = case when x.m ? 'carrier' then x."carrier" else c."carrier" end
  from jsonb_to_recordset($9::jsonb) as x(m jsonb, "__owner" uuid, "id" uuid, "carrier" text)
  where c."id" = x."id" and c."order_id" = x."__owner" and x."__owner" in (select g."id" from guard g)
  returning 1
), i_2 as (
  insert into "shipment" ("id", "carrier", "order_id")
  select x."id", x."carrier", x."__owner"
  from jsonb_to_recordset($10::jsonb) as x("__owner" uuid, "id" uuid, "carrier" text)
  where x."__owner" in (select g."id" from guard g)
  returning "id"
), d_3 as (
  delete from "parcel" c using jsonb_to_recordset($11::jsonb) as d("id" uuid, "__owner" uuid)
  where c."id" = d."id" and c."shipment_id" = d."__owner" and d."__owner" in (select o."id" from "shipment" o where o."order_id" in (select g."id" from guard g))
  returning 1
), u_3 as (
  update "parcel" c set "position" = case when x.m ? 'position' then x."position" else c."position" end,
    "weight" = case when x.m ? 'weight' then x."weight" else c."weight" end
  from jsonb_to_recordset($12::jsonb) as x(m jsonb, "position" int4, "__owner" uuid, "id" uuid, "weight" numeric)
  where c."id" = x."id" and c."shipment_id" = x."__owner" and x."__owner" in (select o."id" from "shipment" o where o."order_id" in (select g."id" from guard g))
  returning 1
), i_3 as (
  insert into "parcel" ("id", "weight", "shipment_id", "position")
  select x."id", x."weight", x."__owner", x."position"
  from jsonb_to_recordset($13::jsonb) as x("position" int4, "__owner" uuid, "id" uuid, "weight" numeric)
  where x."__owner" in (select o."id" from "shipment" o where o."order_id" in (select g."id" from guard g) union all select n."id" from i_2 n)
  returning "id"
)
select case when not exists (select 1 from guard) then null
  else error_on_null(case when (select count(*) from guard) = jsonb_array_length($1::jsonb)
    and (select count(*) from d_0) = jsonb_array_length($2::jsonb)
    and (select count(*) from u_0) = jsonb_array_length($3::jsonb)
    and (select count(*) from i_0) = jsonb_array_length($4::jsonb)
    and (select count(*) from d_1) = jsonb_array_length($5::jsonb)
    and (select count(*) from u_1) = jsonb_array_length($6::jsonb)
    and (select count(*) from i_1) = jsonb_array_length($7::jsonb)
    and (select count(*) from d_2) = jsonb_array_length($8::jsonb)
    and (select count(*) from u_2) = jsonb_array_length($9::jsonb)
    and (select count(*) from i_2) = jsonb_array_length($10::jsonb)
    and (select count(*) from d_3) = jsonb_array_length($11::jsonb)
    and (select count(*) from u_3) = jsonb_array_length($12::jsonb)
    and (select count(*) from i_3) = jsonb_array_length($13::jsonb)
    then (select json_agg(json_build_array(g."id", g."version", g."created_at")) from guard g) end)::text end;

-- Order: delete
delete from "orders" where "id" = $1::uuid and "version" = $2::int8 returning "id"::text;

-- Product: DDL (laboratory)
create table "product" ("id" uuid primary key, "version" int8 not null, "name" text not null, "price" numeric not null, "manufacturer_id" uuid references "manufacturer", "tags" text[] not null, "attributes" jsonb not null);

-- Product: load the roots
select json_build_array(r."id", r."version", r."name", r."price", r."manufacturer_id", r."tags", r."attributes")::text from "product" r where r."id" = any($1::uuid[]);

-- Product: insert a new aggregate
with i_root as (
  insert into "product" ("id", "version", "name", "price", "manufacturer_id", "tags", "attributes")
  select x."id", 0, x."name", x."price", x."manufacturer_id", x."tags", x."attributes"
  from jsonb_to_recordset($1::jsonb) as x("id" uuid, "name" text, "price" numeric, "manufacturer_id" uuid, "tags" text[], "attributes" jsonb)
  returning "product"."id", "product"."version"
)
select error_on_null(case when true then (select json_agg(json_build_array(g."id", g."version")) from i_root g) end)::text;

-- Product: save (update)
with guard as (
  update "product" o set "version" = o."version" + 1,
    "name" = case when x.m ? 'name' then x."name" else o."name" end,
    "price" = case when x.m ? 'price' then x."price" else o."price" end,
    "manufacturer_id" = case when x.m ? 'manufacturer_id' then x."manufacturer_id" else o."manufacturer_id" end,
    "tags" = case when x.m ? 'tags' then x."tags" else o."tags" end,
    "attributes" = case when x.m ? 'attributes' then x."attributes" else o."attributes" end
  from jsonb_to_recordset($1::jsonb) as x("expected" int8, m jsonb, "id" uuid, "name" text, "price" numeric, "manufacturer_id" uuid, "tags" text[], "attributes" jsonb)
  where o."id" = x."id" and o."version" = x."expected"
  returning o."id", o."version"
)
select case when not exists (select 1 from guard) then null
  else error_on_null(case when (select count(*) from guard) = jsonb_array_length($1::jsonb)
    then (select json_agg(json_build_array(g."id", g."version")) from guard g) end)::text end;

-- Product: delete
delete from "product" where "id" = $1::uuid and "version" = $2::int8 returning "id"::text;

-- Customer: DDL (laboratory)
create table "customer" ("id" uuid primary key, "version" int8 not null, "name" text not null, "phones" text[] not null, "address_street" text not null, "address_city" text not null, "address_zip" text);

-- Customer: load the roots
select json_build_array(r."id", r."version", r."name", r."phones", r."address_street", r."address_city", r."address_zip")::text from "customer" r where r."id" = any($1::uuid[]);

-- Customer: insert a new aggregate
with i_root as (
  insert into "customer" ("id", "version", "name", "phones", "address_street", "address_city", "address_zip")
  select x."id", 0, x."name", x."phones", x."address_street", x."address_city", x."address_zip"
  from jsonb_to_recordset($1::jsonb) as x("id" uuid, "name" text, "phones" text[], "address_street" text, "address_city" text, "address_zip" text)
  returning "customer"."id", "customer"."version"
)
select error_on_null(case when true then (select json_agg(json_build_array(g."id", g."version")) from i_root g) end)::text;

-- Customer: save (update)
with guard as (
  update "customer" o set "version" = o."version" + 1,
    "name" = case when x.m ? 'name' then x."name" else o."name" end,
    "phones" = case when x.m ? 'phones' then x."phones" else o."phones" end,
    "address_street" = case when x.m ? 'address_street' then x."address_street" else o."address_street" end,
    "address_city" = case when x.m ? 'address_city' then x."address_city" else o."address_city" end,
    "address_zip" = case when x.m ? 'address_zip' then x."address_zip" else o."address_zip" end
  from jsonb_to_recordset($1::jsonb) as x("expected" int8, m jsonb, "id" uuid, "name" text, "phones" text[], "address_street" text, "address_city" text, "address_zip" text)
  where o."id" = x."id" and o."version" = x."expected"
  returning o."id", o."version"
)
select case when not exists (select 1 from guard) then null
  else error_on_null(case when (select count(*) from guard) = jsonb_array_length($1::jsonb)
    then (select json_agg(json_build_array(g."id", g."version")) from guard g) end)::text end;

-- Customer: delete
delete from "customer" where "id" = $1::uuid and "version" = $2::int8 returning "id"::text;

