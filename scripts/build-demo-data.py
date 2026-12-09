"""Turns the public "Online Retail II" dataset into the files under src/main/resources/demo.

Already done and committed; only needed to rebuild them:
  1. download https://archive.ics.uci.edu/static/public/502/online+retail+ii.zip and unzip it
  2. uv run --no-project --with pandas,python-calamine python scripts/build-demo-data.py online_retail_II.xlsx

Source: Chen, D. (2012). Online Retail II. UCI Machine Learning Repository. https://doi.org/10.24432/C5CG6D (CC BY 4.0)
"""
import gzip
import io
import string
import sys
from pathlib import Path

import pandas as pd

target = Path(__file__).resolve().parent.parent / "src/main/resources/demo"
target.mkdir(parents=True, exist_ok=True)

rows = pd.concat(pd.read_excel(sys.argv[1], sheet_name=None, engine="calamine").values())
rows = rows.rename(columns={"Customer ID": "Customer", "InvoiceDate": "At"}).drop_duplicates()
rows["Invoice"] = rows.Invoice.astype(str)
rows["Sku"] = rows.StockCode.astype(str).str.upper().str.strip()
rows["Cancelled"] = rows.Invoice.str.startswith("C")
rows["Quantity"] = rows.Quantity.where(~rows.Cancelled, -rows.Quantity)
# Keep real goods bought by a known customer; drop postage, bank charges and manual corrections
rows = rows[rows.Customer.notna() & rows.Description.notna() & rows.Sku.str.match(r"^\d{5}")
            & (rows.Quantity > 0) & (rows.Price >= 0.01)]

rows["Value"] = rows.Quantity * rows.Price
items = rows.groupby(["Invoice", "Sku"], as_index=False).agg(Quantity=("Quantity", "sum"), Value=("Value", "sum"))
items["Price"] = (items.Value / items.Quantity).round(2).clip(lower=0.01)

orders = rows.groupby("Invoice", as_index=False).agg(
    Customer=("Customer", "first"), At=("At", "min"), Cancelled=("Cancelled", "first"))
orders["Customer"] = orders.Customer.astype(int)
orders["Cancelled"] = orders.Cancelled.astype(int)

# A sale that was returned in full appears twice: once sold, once returned. Keep only the return.
contents = items.groupby("Invoice")[["Sku", "Quantity"]].apply(lambda g: tuple(g.itertuples(index=False, name=None)))
orders["Key"] = list(zip(orders.Customer, orders.Invoice.map(contents)))
returned = set(orders[orders.Cancelled == 1].Key)
orders = orders[(orders.Cancelled == 1) | ~orders.Key.isin(returned)].drop(columns="Key")
items = items[items.Invoice.isin(orders.Invoice)]

products = rows.sort_values("At").groupby("Sku", as_index=False).agg(Name=("Description", "last"), Price=("Price", "last"))
products["Name"] = products.Name.astype(str).str.strip().map(string.capwords)
products["Price"] = products.Price.round(2)


def write(frame, name):
    text = io.StringIO()
    frame.to_csv(text, index=False, lineterminator="\n")
    with open(target / f"{name}.csv.gz", "wb") as raw, gzip.GzipFile(fileobj=raw, mode="wb", mtime=0, compresslevel=9) as out:
        out.write(text.getvalue().encode())
    print(f"{name}: {len(frame)} rows, {(target / f'{name}.csv.gz').stat().st_size / 1e6:.1f} MB")


write(products, "products")
write(orders, "orders")
write(items[["Invoice", "Sku", "Quantity", "Price"]], "items")
