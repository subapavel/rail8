<xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
  <xsl:param name="p" select="'none'"/>
  <xsl:template match="/"><out p="{$p}"><xsl:value-of select="count(//a)"/></out></xsl:template>
  <xsl:template name="main"><out>main</out><xsl:message>said</xsl:message><xsl:result-document href="two.xml"><two/></xsl:result-document></xsl:template>
  <xsl:template name="fail"><xsl:sequence select="error(xs:QName('XTDE9999'))" xmlns:xs="http://www.w3.org/2001/XMLSchema"/></xsl:template>
</xsl:stylesheet>
