The `.csv.gz` files here are derived from **Online Retail II**: every sale of a real British online shop
between December 2009 and December 2011.

> Chen, D. (2012). Online Retail II [Dataset]. UCI Machine Learning Repository. https://doi.org/10.24432/C5CG6D
> Licensed under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/).

What was changed, by `scripts/build-demo-data.py`: duplicates, postage, bank charges and sales without a customer
were removed, and repeated lines of one invoice were merged. `load.sql` then moves the dates to the last two years and
imports the shop's returns as cancelled orders. Stock, payments and accounts are invented. The data is anonymous:
customers are only numbers.
