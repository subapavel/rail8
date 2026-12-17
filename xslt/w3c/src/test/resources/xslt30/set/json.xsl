<xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" xmlns:xs="http://www.w3.org/2001/XMLSchema" version="3.0">
  <xsl:output method="json"/>
  <xsl:template name="nan"><xsl:sequence select="xs:double('NaN')"/></xsl:template>
</xsl:stylesheet>
