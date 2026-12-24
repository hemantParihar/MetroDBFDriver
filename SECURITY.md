# Security

Fixes go into the latest release only.

To report a security problem, please don't post the details in public. Open an
[issue](https://github.com/hemantParihar/MetroDBFDriver/issues) that says only that you have a security report, and the maintainer will
arrange a private way to send it.

A folder in a `jdbc:dbf:` URL gives the program full access to the `.dbf` files in it. Don't build the URL
or SQL text from untrusted input; use `PreparedStatement` parameters. The driver has no users or passwords:
access is controlled by the file permissions of the folder.
